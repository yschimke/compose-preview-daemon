package ee.schimke.composeai.daemon.client

import ee.schimke.composeai.daemon.SystemPropertyArgs
import ee.schimke.composeai.daemon.config.DaemonProperties
import ee.schimke.composeai.daemon.protocol.DaemonLaunchDescriptor
import ee.schimke.composeai.io.classpathArgFile
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Pre-booted, warm Android sandbox workers handed to the next daemon that needs them
 * (SANDBOX-POOL.md § "Spare workers"). A sandbox does not depend on the catalog (its classes ride
 * the child loader), so adoption replaces a ~4 s boot plus ~6 s warm render with the catalog's
 * first real render.
 *
 * A worker *does* depend on its parent classpath, JVM flags and boot properties, so spares are
 * pooled by [signatureOf]; [ensure] tops up the signature each launch just used.
 *
 * A spare dies with this JVM, on eviction, or with the daemon that adopted it. A daemon that shuts
 * down cleanly releases its workers instead: each announces a fresh port and returns to the pool
 * warm. Boots run one at a time on the pool's thread, because concurrent Robolectric boots thrash
 * the machine.
 */
public class SandboxSparePool(
  private val config: Config = Config(),
  private val log: (String) -> Unit = { System.err.println("compose-ai-spares: $it") },
  /**
   * Seam for tests: how a spare JVM is launched. Production runs [ProcessBuilder] with
   * [ChildEnvironment.Default].
   */
  private val launcher: (command: List<String>, workingDirectory: File) -> Process =
    processLauncher(ChildEnvironment.Default),
) : AutoCloseable {

  /**
   * A pool whose spare JVMs start with [environment] rather than [ChildEnvironment.Default]. A
   * spare becomes a sandbox worker of whichever daemon adopts it, so it should get the same
   * environment that daemon's factory gives it.
   */
  public constructor(
    config: Config = Config(),
    environment: ChildEnvironment,
    log: (String) -> Unit = { System.err.println("compose-ai-spares: $it") },
  ) : this(config, log, processLauncher(environment))

  public data class Config(
    /**
     * Ceiling on spares alive at once, warm or booting, across every signature. Each is a whole
     * Robolectric JVM (~450-570 MB resident once warm), so this is a memory budget first.
     */
    val maxSpares: Int = DEFAULT_MAX_SPARES,
    /** How many spares [ensure] keeps warm per signature — the workers one daemon would adopt. */
    val perSignature: Int = DEFAULT_PER_SIGNATURE,
    /** Wall-clock budget for a spare's JVM launch, sandbox boot, warm render and handshake. */
    val bootTimeoutMs: Long = DaemonProperties.sandboxBootTimeoutMs.read(),
    /** Where spare JVMs run; they write nothing there, but a daemon's own tree may be deleted. */
    val workingDirectory: File = File(System.getProperty("java.io.tmpdir")),
    /**
     * `-XX:TrimNativeHeapInterval`, in milliseconds, for a spare launched on this JVM's own JDK
     * when that JDK is 21 or newer; `0` leaves the flag off. A warm spare idles holding what the
     * boot and the warm render malloc'd and freed — glibc keeps it — and the JVM's periodic
     * `malloc_trim` gives it back: measured on the adoption test's box, 514 → 438 MB resident after
     * five idle seconds, with the catalog's first renders unchanged. Not applied under a
     * `javaLauncher` override, whose version this pool cannot see.
     */
    val trimNativeHeapMs: Long = DEFAULT_TRIM_NATIVE_HEAP_MS,
  )

  /**
   * One spare JVM, from the moment it is queued for launch. [process] is set once the boot thread
   * reaches it, [port] once the handshake arrived; until then it counts as booting, and against the
   * budget — which is what keeps a repeated [ensure] from queueing the same spare twice.
   */
  private class Spare(val signature: String, val archiveSlot: Int) {
    @Volatile var process: Process? = null
    @Volatile var port: Int? = null
    @Volatile var pid: Long? = null
    val alive: Boolean
      get() = process?.isAlive ?: true
  }

  /**
   * A spare handed to a daemon by [reserve] and not yet back. The daemon may release it (a later
   * handshake line on its stdout, see [returned]) or take it down with itself; until one of the two
   * happens it is neither warm nor booting, and it costs the pool nothing but this entry.
   */
  private class Lent(val spare: Spare, val port: Int)

  public data class Snapshot(
    val warm: Int,
    val booting: Int,
    val signatures: Int,
    val adopted: Long,
    val coldLaunches: Long,
    /** Adopted spares their daemon handed back warm, re-entering the pool without a boot. */
    val returned: Long = 0L,
  )

  /** Clock seam for tests; production reads [System.nanoTime]. */
  internal var nanoTime: () -> Long = System::nanoTime

  /**
   * How long a signature must go unreserved before its warm spares may be evicted for another.
   * Without it, many catalogs sharing a one-signature budget evicted each other's spares on every
   * launch (~50 s CPU per boot, none ever adopted). Matches the serve registry's idle-suspend
   * window.
   */
  internal var evictionMinIdleNanos: Long =
    TimeUnit.MINUTES.toNanos(DEFAULT_EVICTION_MIN_IDLE_MINUTES)

  /** How long a [reclaimer] leaves a spare to announce its own return. A seam for tests. */
  internal var reclaimGraceMillis: Long = DEFAULT_RECLAIM_GRACE_MILLIS

  private val lock = ReentrantLock()
  private val spares = mutableListOf<Spare>() // guarded by [lock]
  private val lastReserved = mutableMapOf<String, Long>() // signature → nanoTime; guarded by [lock]
  private val lent = mutableMapOf<Spare, Lent>() // guarded by [lock]
  private var adopted = 0L
  private var coldLaunches = 0L
  private var returned = 0L
  @Volatile private var closed = false
  private val booter = Executors.newSingleThreadExecutor { r ->
    Thread(r, "compose-ai-spare-boot").apply { isDaemon = true }
  }

  /**
   * Take up to [wanted] warm spares for [descriptor]'s signature, removing them from the pool, and
   * return their loopback ports for `composeai.daemon.sandboxWorker.spares`. Empty when the
   * signature has none warm yet — the caller then launches an ordinary cold daemon. Never blocks on
   * a boot: a spare still booting is not handed out.
   */
  public fun reserve(descriptor: DaemonLaunchDescriptor, wanted: Int): List<Int> {
    if (wanted <= 0 || closed) return emptyList()
    val signature = signatureOf(descriptor)
    return lock.withLock {
      lastReserved[signature] = nanoTime()
      val ready =
        spares.filter { it.signature == signature && it.port != null && it.alive }.take(wanted)
      spares.removeAll(ready)
      if (ready.isEmpty()) coldLaunches++ else adopted += ready.size
      ready.map { spare ->
        val port = checkNotNull(spare.port)
        lent[spare] = Lent(spare, port)
        spare.port = null
        port
      }
    }
  }

  /**
   * What to call once the daemon just lent the spares on [ports] has exited, or failed to start: it
   * ends the ones that neither came back nor died with it. A daemon that exits before it connects
   * leaves its spares listening for an adopter that will not come, each a whole Robolectric JVM.
   * Waits [reclaimGraceMillis] first, because a clean release announces itself just before the
   * exit.
   *
   * The loans are captured here, at the hand-off: a returned spare listens on a new port, so by the
   * time the daemon exits its old port may belong to a loan made to another daemon.
   */
  internal fun reclaimer(ports: List<Int>): () -> Unit {
    val loans = lock.withLock { lent.values.filter { it.port in ports } }
    if (loans.isEmpty()) return {}
    return {
      val later = CompletableFuture.delayedExecutor(reclaimGraceMillis, TimeUnit.MILLISECONDS)
      CompletableFuture.runAsync({ reclaim(loans) }, later)
    }
  }

  private fun reclaim(loans: List<Lent>) {
    val stranded = lock.withLock {
      pruneDead()
      loans.filter { lent[it.spare] === it }.map { it.spare }.also { lent.keys.removeAll(it) }
    }
    stranded.forEach { spare ->
      log("spare for ${spare.signature} (pid=${spare.pid}) outlived its daemon; killing it")
      spare.process?.destroyForcibly()
    }
  }

  /**
   * Keep [Config.perSignature] spares warm for [descriptor]'s signature, launching the missing ones
   * one at a time in the background. Within the total budget: a spare of the least recently
   * reserved *other* signature is evicted to make room once that signature has been idle for
   * [evictionMinIdleNanos]; when every spare belongs to a signature reserved more recently than
   * this one, or within that window, nothing is launched. Idempotent — call it on every launch.
   */
  public fun ensure(descriptor: DaemonLaunchDescriptor) {
    if (closed || config.maxSpares <= 0 || config.perSignature <= 0) return
    val signature = signatureOf(descriptor)
    val queued = lock.withLock {
      lastReserved.putIfAbsent(signature, nanoTime())
      pruneDead()
      val have = spares.count { it.signature == signature }
      var room = config.maxSpares - spares.size
      val missing = config.perSignature - have
      while (missing > room) {
        val victim =
          spares
            .filter { it.signature != signature && it.port != null }
            .minByOrNull { lastReserved[it.signature] ?: 0L } ?: break
        val victimReserved = lastReserved[victim.signature] ?: 0L
        if (victimReserved > (lastReserved[signature] ?: 0L)) break
        // Recently used: keep it, and let this signature boot cold. See [evictionMinIdleNanos].
        if (nanoTime() - victimReserved < evictionMinIdleNanos) break
        evict(victim, "evicted for signature $signature")
        room++
      }
      List(minOf(missing, room).coerceAtLeast(0)) {
        // Lent spares still hold their archive files, and may come back.
        val used =
          (spares + lent.keys).filter { it.signature == signature }.map { it.archiveSlot }.toSet()
        val slot = (0 until config.perSignature).firstOrNull { it !in used } ?: spares.size
        Spare(signature, slot).also { spares += it }
      }
    }
    // One boot at a time, on the pool's thread — the queue is the serialisation.
    queued.forEach { spare -> booter.execute { runCatching { launchSpare(spare, descriptor) } } }
  }

  /**
   * The identity a spare is generic within: the daemon classpath in order, the JVM flags (minus the
   * class-data-sharing archive path, which is per JVM), the launcher, and the system properties
   * that shape the sandbox boot. Everything else about a catalog reaches the worker at adoption.
   */
  public fun signatureOf(descriptor: DaemonLaunchDescriptor): String {
    val digest = MessageDigest.getInstance("SHA-256")
    fun feed(s: String) {
      digest.update(s.toByteArray(Charsets.UTF_8))
      digest.update(0)
    }
    feed(descriptor.javaLauncher ?: "")
    descriptor.classpath.forEach(::feed)
    descriptor.jvmArgs.filterNot { it.startsWith(SHARED_ARCHIVE_FLAG) }.forEach(::feed)
    bootSystemProperties(descriptor).toSortedMap().forEach { (k, v) -> feed("$k=$v") }
    return digest.digest().joinToString("") { "%02x".format(it) }.take(16)
  }

  public fun snapshot(): Snapshot = lock.withLock {
    pruneDead()
    Snapshot(
      warm = spares.count { it.port != null },
      booting = spares.count { it.port == null },
      signatures = spares.map { it.signature }.distinct().size,
      adopted = adopted,
      coldLaunches = coldLaunches,
      returned = returned,
    )
  }

  override fun close() {
    closed = true
    booter.shutdownNow()
    val all = lock.withLock { spares.toList().also { spares.clear() } }
    all.forEach { it.process?.destroyForcibly() }
    // Lent spares are their daemons' now; a daemon that releases one after this finds the pool
    // closed and the returnee is killed on arrival ([returned]).
  }

  // ---- internals -----------------------------------------------------------------------------

  private fun launchSpare(spare: Spare, descriptor: DaemonLaunchDescriptor) {
    // Dropped while queued (the pool closed): nothing to launch.
    if (closed || lock.withLock { spare !in spares }) return
    val signature = spare.signature
    val launch = buildSpareCommand(descriptor, spare.archiveSlot)
    try {
      val process =
        try {
          launcher(launch.argv, config.workingDirectory)
        } catch (t: Throwable) {
          log("could not launch a spare for $signature: ${t.javaClass.simpleName}: ${t.message}")
          lock.withLock { spares.remove(spare) }
          return
        }
      spare.process = process
      pump(process.errorStream, "spare-$signature")
      // The handshake is the one stdout line we parse; everything else is diagnostics.
      val handshake = awaitHandshake(spare, process)
      if (handshake == null) {
        if (closed) log("spare for $signature was still booting when the pool closed")
        else
          log("spare for $signature did not come up within ${config.bootTimeoutMs}ms; killing it")
        lock.withLock { spares.remove(spare) }
        process.destroyForcibly()
        return
      }
      spare.pid = handshake.first
      spare.port = handshake.second
      log("spare for $signature warm (pid=${handshake.first}, port=${handshake.second})")
    } finally {
      launch.cleanup()
    }
  }

  /**
   * Reads the spare's stdout until [SPARE_HANDSHAKE_PREFIX] appears, then keeps pumping it to
   * stderr. Returns `(pid, port)`, or `null` on timeout or EOF (the spare died booting).
   */
  private fun awaitHandshake(spare: Spare, process: Process): Pair<Long, Int>? {
    val result = CompletableFuture<Pair<Long, Int>?>()
    Thread(
        {
          try {
            process.inputStream.bufferedReader().useLines { lines ->
              for (line in lines) {
                if (line.startsWith(SPARE_HANDSHAKE_PREFIX)) {
                  val handshake = parseHandshake(line)
                  if (!result.isDone) result.complete(handshake)
                  // A later handshake is the worker back from a daemon that released it.
                  else if (handshake != null) returned(spare, handshake.second)
                } else {
                  System.err.println("[spare-${spare.signature}] $line")
                }
              }
            }
          } finally {
            result.complete(null)
          }
        },
        "compose-ai-spare-${spare.signature}-stdout",
      )
      .apply {
        isDaemon = true
        start()
      }
    return try {
      result.get(config.bootTimeoutMs, TimeUnit.MILLISECONDS)
    } catch (_: Throwable) {
      null
    }
  }

  private fun pump(stream: java.io.InputStream, tag: String) {
    Thread(
        {
          stream.bufferedReader().useLines { lines ->
            lines.forEach { System.err.println("[$tag] $it") }
          }
        },
        "compose-ai-$tag-stderr",
      )
      .apply {
        isDaemon = true
        start()
      }
  }

  /**
   * A lent spare announced a fresh port: its daemon released it on shutdown. Back into the pool as
   * warm, unless the pool has closed or is full — then it is killed, like any spare over budget. (A
   * returnee never displaces a warm spare of another signature: those were kept on purpose.)
   */
  private fun returned(spare: Spare, port: Int) {
    val verdict = lock.withLock {
      val loan = lent.remove(spare)
      when {
        loan == null -> "returned a port it was never lent on"
        closed -> "returned after the pool closed"
        spares.size >= config.maxSpares -> "returned to a full pool"
        else -> {
          spare.port = port
          spares += spare
          returned++
          null
        }
      }
    }
    if (verdict == null) {
      log("spare for ${spare.signature} (pid=${spare.pid}) returned warm, port=$port")
    } else {
      log("spare for ${spare.signature} (pid=${spare.pid}) $verdict; killing it")
      spare.process?.destroyForcibly()
    }
  }

  /** Caller holds [lock]. Drops spares whose JVM is gone (a boot failure, or a kill). */
  private fun pruneDead() {
    spares.removeAll { !it.alive }
    lent.keys.removeAll { !it.alive } // died with its daemon: nothing is coming back
  }

  /** Caller holds [lock]. */
  private fun evict(spare: Spare, why: String) {
    spares.remove(spare)
    spare.process?.destroyForcibly()
    log("spare for ${spare.signature} (pid=${spare.pid}) $why")
  }

  /**
   * The spare's argv: the daemon's own launcher, flags and classpath, the boot-time system
   * properties, and the worker entry point in spare mode. Pure; the test reads it.
   */
  internal fun spareCommand(
    descriptor: DaemonLaunchDescriptor,
    archiveSlot: Int,
    javaFeatureVersion: Int = Runtime.version().feature(),
  ): List<String> = buildSpareCommand(descriptor, archiveSlot, javaFeatureVersion).argv

  internal fun buildSpareCommand(
    descriptor: DaemonLaunchDescriptor,
    archiveSlot: Int,
    javaFeatureVersion: Int = Runtime.version().feature(),
  ): LaunchCommand {
    val launchDir = SystemPropertyArgs.newLaunchArgDir()
    val argv = buildList {
      add(descriptor.javaLauncher ?: File(System.getProperty("java.home"), "bin/java").absolutePath)
      // One class-data-sharing archive per spare slot, like the daemon gives each worker slot:
      // two JVMs dumping into one file at exit is a torn archive.
      descriptor.jvmArgs.forEach { arg ->
        if (arg.startsWith(SHARED_ARCHIVE_FLAG)) {
          val path = arg.removePrefix(SHARED_ARCHIVE_FLAG)
          val stem = path.removeSuffix(".jsa")
          val ext = if (path.endsWith(".jsa")) ".jsa" else ""
          add("$SHARED_ARCHIVE_FLAG$stem-spare$archiveSlot$ext")
        } else add(arg)
      }
      // A spare idles with what its boot and warm render left committed. `SandboxWorkerMain`
      // collects once after the warm render; these ratios let that collection give the heap
      // back (the defaults, 40/70, keep it), ~35-45 MB resident per spare. Only when the
      // descriptor does not decide the ratios itself.
      if (descriptor.jvmArgs.none { it.startsWith("-XX:MaxHeapFreeRatio=") }) {
        add("-XX:MaxHeapFreeRatio=30")
      }
      if (descriptor.jvmArgs.none { it.startsWith("-XX:MinHeapFreeRatio=") }) {
        add("-XX:MinHeapFreeRatio=10")
      }
      if (
        config.trimNativeHeapMs > 0 &&
          descriptor.javaLauncher == null &&
          descriptor.jvmArgs.none { it.startsWith(TRIM_NATIVE_HEAP_FLAG) } &&
          javaFeatureVersion >= 21
      ) {
        // Experimental on 21, a product flag from 22; the unlock is harmless either way.
        add("-XX:+UnlockExperimentalVMOptions")
        add("$TRIM_NATIVE_HEAP_FLAG${config.trimNativeHeapMs}")
      }
      bootSystemProperties(descriptor).forEach { (k, v) -> add("-D$k=$v") }
      add("-D${DaemonProperties.Names.SANDBOX_WORKER_SPARE}=true")
      add("-D${DaemonProperties.Names.SANDBOX_COUNT}=1")
      add("-D${DaemonProperties.Names.BACKGROUND_SANDBOX_BOOT}=false")
      add(classpathArgFile(descriptor.classpath, launchDir))
      add(SANDBOX_WORKER_MAIN_CLASS)
    }
    return LaunchCommand(
      argv = argv,
      cleanup = { SystemPropertyArgs.deleteRecursivelyNoFollow(launchDir) },
    )
  }

  /**
   * The system properties a sandbox boot depends on, and therefore the only ones a spare is
   * launched with: Robolectric's own (`robolectric.*`: SDK pin, offline mode, dependency dir,
   * graphics mode), `android.*` / `roborazzi.*`, and the daemon knobs the sandbox runner or the JVM
   * reads before any catalog is known. Everything else — class dirs, the previews manifest, output
   * and data directories, the IR dir — is the catalog's, and arrives at adoption.
   */
  internal fun bootSystemProperties(descriptor: DaemonLaunchDescriptor): Map<String, String> =
    descriptor.systemProperties.filterKeys { key ->
      BOOT_PROPERTY_PREFIXES.any { key.startsWith(it) } || key in BOOT_PROPERTIES
    }

  public companion object {
    public const val DEFAULT_MAX_SPARES: Int = 4
    public const val DEFAULT_PER_SIGNATURE: Int = 2
    public const val DEFAULT_TRIM_NATIVE_HEAP_MS: Long = 1_000L
    private const val DEFAULT_EVICTION_MIN_IDLE_MINUTES = 10L
    private const val DEFAULT_RECLAIM_GRACE_MILLIS = 5_000L

    private const val TRIM_NATIVE_HEAP_FLAG = "-XX:TrimNativeHeapInterval="

    /** Mirrors `SandboxWorkerMain.SPARE_HANDSHAKE_PREFIX`; the two must agree as bytes. */
    public const val SPARE_HANDSHAKE_PREFIX: String = "composeai-spare-worker: listening"

    /** `ee.schimke.composeai.daemon.pool.SandboxWorkerMain` — the worker entry point. */
    public const val SANDBOX_WORKER_MAIN_CLASS: String =
      "ee.schimke.composeai.daemon.pool.SandboxWorkerMain"

    private const val SHARED_ARCHIVE_FLAG = "-XX:SharedArchiveFile="

    private val BOOT_PROPERTY_PREFIXES = listOf("robolectric.", "android.", "roborazzi.")

    private val BOOT_PROPERTIES =
      setOf(
        DaemonProperties.Names.USER_CLASS_PACKAGES,
        DaemonProperties.Names.USE_CONSUMER_APPLICATION,
        // Robolectric reads the SDK at sandbox bootstrap, before the configure request lands.
        DaemonProperties.Names.SANDBOX_SDK,
        DaemonProperties.Names.MAX_HEAP_MB,
        DaemonProperties.Names.SANDBOX_BOOT_TIMEOUT_MS,
        DaemonProperties.Names.WARM_RENDER_ON_BOOT,
        DaemonProperties.Names.STARTUP_QUIET,
        // `SandboxHoldingRunner` instruments these packages and `ShadowSystem` when the sandbox
        // boots, so a spare booted without them cannot pin a sandbox-loaded consumer class's clock.
        RobolectricConfig.CLOCK_PACKAGES_PROPERTY,
      )

    private val HANDSHAKE = Regex("""pid=(\d+) port=(\d+)""")

    /** The production launcher: [ProcessBuilder], with [environment] applied. */
    internal fun processLauncher(
      environment: ChildEnvironment,
    ): (command: List<String>, workingDirectory: File) -> Process = { command, dir ->
      ProcessBuilder(command)
        .directory(dir)
        .redirectErrorStream(false)
        .redirectOutput(ProcessBuilder.Redirect.PIPE)
        .redirectError(ProcessBuilder.Redirect.PIPE)
        .applyEnvironment(environment)
        .start()
    }

    internal fun parseHandshake(line: String): Pair<Long, Int>? {
      val m = HANDSHAKE.find(line) ?: return null
      return m.groupValues[1].toLong() to m.groupValues[2].toInt()
    }
  }
}
