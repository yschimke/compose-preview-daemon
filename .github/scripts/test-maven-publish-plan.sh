#!/usr/bin/env bash
# Self-test for maven-publish-plan.sh, run by CI on every PR.
#
# The plan only ever runs during a release, and both of its failure directions are quiet: too broad
# and a release uploads every coordinate for a comment edit (compose-ai-tools#5532 measured 7 of 13
# releases going full), too narrow and a module whose POM moved is never uploaded, which Central cannot repair.
# Each case builds a throwaway repository with a baseline tag, makes one change, and pins the exact
# set the plan prints. Ported from compose-ai-tools, whose cases mirror the releases it measured
# (compose-ai-tools#5576); the sibling, verification-only and root-tasks cases mirror v3.8.0, v3.7.0
# and v3.8.4 here.
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
UNDER_TEST="${SCRIPT_DIR}/maven-publish-plan.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "${tmp}"' EXIT

failures=0
fail() {
  echo "FAIL: $1" >&2
  failures=$((failures + 1))
}

ALL="alpha beta gamma"

repo="${tmp}/repo"
mkdir -p "${repo}"
cd "${repo}" || exit 1
git init -q -b main
git config user.email test@example.com
git config user.name test

mkdir -p alpha beta lib/gamma bom build-logic/src/main/kotlin/ee/schimke/composeai/buildlogic build-logic/src/test/kotlin gradle
cat > settings.gradle.kts <<'EOF'
include(":alpha")
include(":beta")
include(":gamma")
project(":gamma").projectDir = file("lib/gamma")
include(":impl")
project(":impl").projectDir = file("lib/impl")
include(":bom")

dependencyResolutionManagement {
  versionCatalogs {
    // Snapshot mode overrides the ref; that writes the entry, it does not use it.
    create("libs") { version("okio", "9.9.9-SNAPSHOT") }
  }
}
EOF
cat > build.gradle.kts <<'EOF'
// The root build.
plugins { alias(libs.plugins.kotlin.jvm) apply false }

tasks.register("hello") { doLast { println("hi") } }
EOF
cat > alpha/build.gradle.kts <<'EOF'
plugins { id("composeai.maven-publishing") }
dependencies {
  implementation(libs.okio)
  api(libs.composeai.daemon.protocol)
  implementation(libs.mixed.other)
}
EOF
cat > root-tasks.gradle.kts <<'EOF'
tasks.register("printPublishTasks") { doLast { println(":alpha:publish") } }
EOF
cat > build-logic/src/main/kotlin/ee/schimke/composeai/buildlogic/ComposeAiAbiValidationPlugin.kt <<'EOF'
package ee.schimke.composeai.buildlogic

class ComposeAiAbiValidationPlugin
EOF
cat > beta/build.gradle.kts <<'EOF'
plugins { id("composeai.maven-publishing") }
dependencies {
  implementation(project(":alpha"))
  implementation(libs.sibling.runtime)
  implementation(libs.rc.player.runtime)
  implementation(
    libs.androidx
      .core
      .ktx
  )
}
EOF
# The BOM: a platform project, so not one of the modules, with a sibling BOM import of its own.
cat > bom/build.gradle.kts <<'EOF'
plugins { id("composeai.maven-publishing-platform") }
javaPlatform { allowDependencies() }
dependencies { api(platform(libs.composeai.contracts.bom)) }
composeAiPlatformPublishing {
  coordinates(artifactId = "compose-preview-daemon-bom", displayName = "BOM", description = "BOM")
}
EOF
cat > lib/gamma/build.gradle.kts <<'EOF'
plugins {
  id("composeai.maven-publishing")
  alias(libs.plugins.wire)
}
dependencies { implementation(libs.bundles.net) }
// Baked into the artifact, as compose-ai-tools' Gradle plugin bakes in the daemon version.
val embeddedPlayerVersion = libs.versions.siblingTools.get()
EOF
mkdir -p lib/gamma/src/jvmMain/kotlin
echo 'class Gamma' > lib/gamma/src/jvmMain/kotlin/Gamma.kt
# An unpublished project gamma bundles, the way `:daemon:core` bundles `:daemon:warm-compiler-impl`
# through a named configuration rather than a plain `project(":x")`.
mkdir -p lib/impl/src/main/kotlin lib/impl/src/test/kotlin
cat > lib/impl/build.gradle.kts <<'EOF2'
plugins { id("composeai.base-conventions") }
EOF2
echo 'class Impl' > lib/impl/src/main/kotlin/Impl.kt
echo 'class ImplTest' > lib/impl/src/test/kotlin/ImplTest.kt
cat >> lib/gamma/build.gradle.kts <<'EOF2'
val bundled = configurations.create("bundled")
dependencies { bundled(project(path = ":impl", configuration = "jars")) }
EOF2
cat > build-logic/src/main/kotlin/Conventions.kt <<'EOF'
package conventions

// Reads the Kotlin version off the catalog.
fun kotlinVersion(libs: Any) = find(libs, "kotlinCore")

fun find(libs: Any, name: String): String = name
EOF
cat > build-logic/src/main/kotlin/Raw.kt <<'EOF'
package conventions

val banner = """
// not a comment: this is inside a raw string
"""
EOF
cat > build-logic/src/test/kotlin/ConventionsTest.kt <<'EOF'
package conventions

class ConventionsTest
EOF
cat > gradle/libs.versions.toml <<'EOF'
[versions]
junit-bom = "6.0.0"
# The Kotlin core libraries.
kotlinCore = "2.1.0"
kotlin = "2.1.0"
okio = "3.9.0"
okhttp = "4.12.0"
androidx-core = "1.13.0"
wire = "5.0.0"
unused = "1.0"
composeai-contracts = "3.0.0"
siblingTools = "1.0.0"
rcplayers = "1.0.0"
mixed = "1.0.0"

[libraries]
junit-bom = { module = "org.junit:junit-bom", version.ref = "junit-bom" }
composeai-daemon-protocol = { module = "ee.schimke.composeai:daemon-protocol", version.ref = "composeai-contracts" }
composeai-contracts-bom = { module = "ee.schimke.composeai:compose-preview-contracts-bom", version.ref = "composeai-contracts" }
sibling-runtime = { module = "ee.schimke.composeai:sibling-runtime", version.ref = "siblingTools" }
rc-player-runtime = { module = "ee.schimke.composeai:rc-player-runtime", version.ref = "rcplayers" }
mixed-sibling = { module = "ee.schimke.composeai:screen-document", version.ref = "mixed" }
mixed-other = { module = "com.example:other", version.ref = "mixed" }
okio = { module = "com.squareup.okio:okio", version.ref = "okio" }
okhttp = { module = "com.squareup.okhttp3:okhttp", version.ref = "okhttp" }
okhttp-logging = { module = "com.squareup.okhttp3:logging-interceptor", version.ref = "okhttp" }
androidx-core-ktx = { module = "androidx.core:core-ktx", version.ref = "androidx-core" }
kotlin-stdlib = { module = "org.jetbrains.kotlin:kotlin-stdlib", version.ref = "kotlinCore" }

[bundles]
net = ["okhttp", "okhttp-logging"]

[plugins]
kotlin-jvm = { id = "org.jetbrains.kotlin.jvm", version.ref = "kotlin" }
wire = { id = "com.squareup.wire", version.ref = "wire" }
EOF
printf '%s\n' 'dependencies {' '  testImplementation(libs.junit.bom)' '}' >> alpha/build.gradle.kts
cat > build-logic/src/main/kotlin/TestConventions.kt <<'EOF'
package conventions

// test-only: begin
fun junit(libs: Any) = add("testImplementation", find(libs, "junit-bom"))
// test-only: end
fun configureTests() {
  tasks.withType<Test>().configureEach { useJUnit() }
  tasks.withType<Test>().configureEach {
    systemProperty("history", "true")
  }
}
EOF
[ -f build-logic/build.gradle.kts ] || echo 'plugins { `kotlin-dsl` }' > build-logic/build.gradle.kts
git add -A
git commit -q -m base
git tag v1.0.0

printf '{"modules":{%s}}\n' "$(for a in ${ALL} compose-preview-daemon-bom; do printf '"%s":"1.0.0",' "${a}"; done | sed 's/,$//')" \
  > "${tmp}/manifest.json"

# check <name> <expected set, space separated> — runs a case from a clean checkout of the baseline.
# The change is applied by the function named `change_<name>` and committed first.
check() {
  local name="$1" expected="$2" actual
  git checkout -q -f v1.0.0
  git clean -qfdx
  git checkout -q -B "case-${name}"
  "change_${name}"
  git add -A
  git commit -q --allow-empty -m "${name}"
  actual="$("${UNDER_TEST}" --head HEAD --manifest "${tmp}/manifest.json" 2> "${tmp}/${name}.log" |
    tr '\n' ' ' | sed 's/ $//')"
  if [ "${actual}" != "${expected}" ]; then
    fail "${name}: expected [${expected}], got [${actual}]"
    sed 's/^/    /' "${tmp}/${name}.log" >&2
  else
    echo "ok: ${name}"
  fi
}

# Nothing changed: nothing publishes.
change_nothing() { :; }
check nothing ""

# v3.27.5: the warm compiler changed only in an unpublished project that `daemon-core` bundles, and
# nothing republished `daemon-core`, so the fix never reached Central. A bundled project's change is
# a change to every module that bundles it.
change_bundled_main() { echo 'class Impl { val fixed = true }' > lib/impl/src/main/kotlin/Impl.kt; }
check bundled_main "gamma"

# ...but, as for a module's own tests, not when only its tests changed.
change_bundled_test_only() { echo 'class ImplTest { val more = 1 }' > lib/impl/src/test/kotlin/ImplTest.kt; }
check bundled_test_only ""

# v2.21.2: a comment-only edit to the root build.
change_root_comment_only() {
  python3 - <<'PY'
p = "build.gradle.kts"
s = open(p).read().replace("// The root build.\n", "// The root build, reworded.\n\n  // And a new line.\n")
open(p, "w").write(s)
PY
}
check root_comment_only ""

# A real edit to the root build still publishes everything.
change_root_code() { sed -i 's/println("hi")/println("hello")/' build.gradle.kts; }
check root_code "${ALL}"

# A trailing comment after code is not judged: only whole-line comments are.
change_root_trailing_comment() { sed -i 's/apply false }/apply false } \/\/ root plugins/' build.gradle.kts; }
check root_trailing_comment "${ALL}"

# v2.21.1: a build-logic test change on its own.
change_build_logic_test_only() { echo 'class AnotherTest' >> build-logic/src/test/kotlin/ConventionsTest.kt; }
check build_logic_test_only ""

# build-logic's main sources still publish everything.
change_build_logic_main() { echo 'val x = 1' >> build-logic/src/main/kotlin/Conventions.kt; }
check build_logic_main "${ALL}"

# A build-logic main source moved into a test directory is still a main-source change: rename
# detection would report only the (test-only) destination and exempt it.
change_build_logic_main_moved_to_test() { git mv build-logic/src/main/kotlin/Conventions.kt build-logic/src/test/kotlin/Conventions.kt; }
check build_logic_main_moved_to_test "${ALL}"

# A comment edit in build-logic main is comment-only.
change_build_logic_comment() { sed -i 's|// Reads the Kotlin version off the catalog.|// Reads it.|' build-logic/src/main/kotlin/Conventions.kt; }
check build_logic_comment ""

# ...but not in a file holding a raw string, where `//` at line start may be content.
change_raw_string_comment() { sed -i 's|// not a comment|// still not a comment|' build-logic/src/main/kotlin/Raw.kt; }
check raw_string_comment "${ALL}"

# v2.25.0 / v2.23.0: a catalog bump used by one module publishes it and its dependents only.
# `okio` is also named in a settings `version("okio", …)` override, which must not count as a use.
change_catalog_one_module() { sed -i 's/okio = "3.9.0"/okio = "3.10.0"/' gradle/libs.versions.toml; }
check catalog_one_module "alpha beta"

# An accessor ktfmt wrapped across lines (`libs.androidx\n.core\n.ktx`) is still found.
change_catalog_wrapped_accessor() { sed -i 's/androidx-core = "1.13.0"/androidx-core = "1.15.0"/' gradle/libs.versions.toml; }
check catalog_wrapped_accessor "beta"

# A version ref reaches a bundle through its libraries.
change_catalog_bundle_via_ref() { sed -i 's/okhttp = "4.12.0"/okhttp = "5.0.0"/' gradle/libs.versions.toml; }
check catalog_bundle_via_ref "gamma"

# A plugin alias used by one module.
change_catalog_plugin() { sed -i 's/wire = "5.0.0"/wire = "5.1.0"/' gradle/libs.versions.toml; }
check catalog_plugin "gamma"

# A catalog entry nobody uses publishes nothing.
change_catalog_unused() { sed -i 's/unused = "1.0"/unused = "2.0"/' gradle/libs.versions.toml; }
check catalog_unused ""

# A comment-only catalog edit publishes nothing.
change_catalog_comment() { sed -i 's/# The Kotlin core libraries./# Kotlin./' gradle/libs.versions.toml; }
check catalog_comment ""

# v2.24.0: a catalog entry build-logic reads (by string, `find(libs, "kotlinCore")`) publishes all.
change_catalog_used_by_build_logic() { sed -i 's/kotlinCore = "2.1.0"/kotlinCore = "2.2.0"/' gradle/libs.versions.toml; }
check catalog_used_by_build_logic "${ALL}"

# A catalog entry the root build uses (`libs.plugins.kotlin.jvm`) publishes all.
change_catalog_used_by_root() { sed -i 's/^kotlin = "2.1.0"/kotlin = "2.2.0"/' gradle/libs.versions.toml; }
check catalog_used_by_root "${ALL}"

# A catalog the plan cannot parse publishes all.
change_catalog_unparseable() { echo 'this is = = not toml' >> gradle/libs.versions.toml; }
check catalog_unparseable "${ALL}"

# A section the plan does not model publishes all.
change_catalog_unknown_section() { printf '\n[metadata]\nformat.version = "1.1"\n' >> gradle/libs.versions.toml; }
check catalog_unknown_section "${ALL}"

# What runs the build, not what it builds: nothing publishes.
change_wrapper() { mkdir -p gradle/wrapper && echo 'distributionUrl=x' > gradle/wrapper/gradle-wrapper.properties; }
check wrapper ""
change_build_logic_settings() { echo 'include(":y")' >> build-logic/settings.gradle.kts; }
check build_logic_settings ""

# Any other file under gradle/ is still shared.
change_gradle_other() { echo 'x' > gradle/other.gradle.kts; }
check gradle_other "${ALL}"

# A new, unpublished module: nothing publishes.
change_new_module() {
  mkdir -p fresh && echo 'plugins {}' > fresh/build.gradle.kts
  printf '%s\n' '// A new one.' 'include(":fresh")' 'project(":fresh").projectDir = file("fresh")' >> settings.gradle.kts
}
check new_module ""

# A listed module moved, or any other line in settings: everything publishes.
change_module_moved() { echo 'project(":alpha").projectDir = file("alpha")' >> settings.gradle.kts; }
check module_moved "${ALL}"
change_settings_other() { echo 'enableFeaturePreview("X")' >> settings.gradle.kts; }
check settings_other "${ALL}"

# A module change still propagates to dependents alongside a catalog change.
change_catalog_and_module() {
  sed -i 's/wire = "5.0.0"/wire = "5.1.0"/' gradle/libs.versions.toml
  echo 'description = "touched"' >> alpha/build.gradle.kts
}
check catalog_and_module "alpha beta gamma"

# v3.8.0 / v3.8.3 / v3.10.1: a sibling repository's coordinate moved and nothing else did. No
# module publishes -- but the BOM imports the contracts BOM at that ref, so it publishes alone.
change_catalog_sibling_only() { sed -i 's/composeai-contracts = "3.0.0"/composeai-contracts = "3.1.0"/' gradle/libs.versions.toml; }
check catalog_sibling_only "compose-preview-daemon-bom"

# A sibling the BOM does not use moves no module and not the BOM either.
change_catalog_sibling_not_in_bom() { sed -i 's/sibling-runtime", version.ref = "siblingTools"/sibling-runtime", version = "1.0.1"/' gradle/libs.versions.toml; }
check catalog_sibling_not_in_bom ""

# An rc-players bump can change Kotlin/@Composable default-parameter ABI without source edits, so
# it must still republish modules that compile against it (beta), not leave them on a stale jar.
change_catalog_rcplayers_abi_input() { sed -i 's/rcplayers = "1.0.0"/rcplayers = "1.1.0"/' gradle/libs.versions.toml; }
check catalog_rcplayers_abi_input "beta"

# An edit to the BOM's own build script publishes the BOM alone.
change_bom_script() { echo 'description = "touched"' >> bom/build.gradle.kts; }
check bom_script "compose-preview-daemon-bom"

# When a module publishes, the BOM rides along with the non-empty set and is not printed.
change_bom_and_module() {
  echo 'description = "touched"' >> bom/build.gradle.kts
  echo 'description = "touched"' >> lib/gamma/build.gradle.kts
}
check bom_and_module "gamma"

# A version shared by a sibling coordinate and a third-party one is still an input.
change_catalog_sibling_shared_version() { sed -i 's/mixed = "1.0.0"/mixed = "1.1.0"/' gradle/libs.versions.toml; }
check catalog_sibling_shared_version "alpha beta"

# A sibling bump alongside a code change publishes the changed module and its dependents only.
change_catalog_sibling_and_module() {
  sed -i 's/composeai-contracts = "3.0.0"/composeai-contracts = "3.1.0"/' gradle/libs.versions.toml
  echo 'description = "touched"' >> lib/gamma/build.gradle.kts
}
check catalog_sibling_and_module "gamma"

# An entry that stops naming a sibling coordinate is an ordinary change.
change_catalog_sibling_retargeted() { sed -i 's/ee.schimke.composeai:daemon-protocol/com.example:protocol/' gradle/libs.versions.toml; }
check catalog_sibling_retargeted "alpha beta"

# A sibling version a build script reads as a value can be baked into an artifact: still an input
# for the module that reads it (gamma), while beta's library on the same version stays a floor.
change_catalog_sibling_version_read() { sed -i 's/siblingTools = "1.0.0"/siblingTools = "1.1.0"/' gradle/libs.versions.toml; }
check catalog_sibling_version_read "gamma"

# A module whose only change is in test source sets publishes nothing: no artifact carries them.
change_module_test_only() {
  mkdir -p alpha/src/test/kotlin lib/gamma/src/jvmTest/kotlin beta/src/androidUnitTest/kotlin
  echo 'class AlphaTest' > alpha/src/test/kotlin/AlphaTest.kt
  echo 'class GammaTest' > lib/gamma/src/jvmTest/kotlin/GammaTest.kt
  echo 'class BetaTest' > beta/src/androidUnitTest/kotlin/BetaTest.kt
  # A target name with digits, as the KMP native targets have.
  mkdir -p lib/gamma/src/iosArm64Test/kotlin
  echo 'class GammaArmTest' > lib/gamma/src/iosArm64Test/kotlin/GammaArmTest.kt
}
check module_test_only ""

# ...but `src/testFixtures` is published as a variant (`:daemon:desktop`, `:daemon:android`).
change_module_test_fixtures() {
  mkdir -p alpha/src/testFixtures/kotlin
  echo 'class AlphaFixture' > alpha/src/testFixtures/kotlin/AlphaFixture.kt
}
check module_test_fixtures "alpha beta"

# A test change beside a main change still publishes the module.
change_module_test_and_main() {
  mkdir -p alpha/src/test/kotlin alpha/src/main/kotlin
  echo 'class AlphaTest' > alpha/src/test/kotlin/AlphaTest.kt
  echo 'class Alpha' > alpha/src/main/kotlin/Alpha.kt
}
check module_test_and_main "alpha beta"

# A main source moved into a test directory is still a main-source change (`--no-renames`).
change_module_main_moved_to_test() {
  mkdir -p lib/gamma/src/jvmTest/kotlin
  git mv lib/gamma/src/jvmMain/kotlin/Gamma.kt lib/gamma/src/jvmTest/kotlin/Gamma.kt
}
check module_main_moved_to_test "gamma"

# v3.7.0: verification-only build logic is not a shared input.
change_verification_only() { echo 'val gate = 1' >> build-logic/src/main/kotlin/ee/schimke/composeai/buildlogic/ComposeAiAbiValidationPlugin.kt; }
check verification_only ""

# v3.8.4: release wiring lives in root-tasks.gradle.kts, outside the shared set.
change_root_tasks() { sed -i 's/:alpha:publish/:alpha:publishAndReleaseToMavenCentral/' root-tasks.gradle.kts; }
check root_tasks ""

# Test wiring in shared build files. compose-ai-tools' move to JUnit 6 (2.115.4) changed no artifact and
# would have published all 32 modules. What is between `// test-only: begin` and `// test-only: end`
# is left out of the comparison; anything in doubt still publishes everything.

# An edit inside a test-only region: nothing publishes.
change_marked_edit() {
  sed -i 's/"testImplementation"/"testRuntimeOnly"/' build-logic/src/main/kotlin/TestConventions.kt
}
check marked_edit ""

# New wiring between markers, beside code that stays: nothing publishes.
change_marked_new() {
  printf '%s\n' '// test-only: begin' 'fun launcher() = add("testRuntimeOnly", "launcher")' '// test-only: end' >> build-logic/src/main/kotlin/TestConventions.kt
}
check marked_new ""

# A new build-logic file that is all test wiring: nothing publishes.
change_marked_new_file() {
  printf '%s\n' '// test-only: begin' 'package conventions' 'class JUnitPlugin { fun x() = 1 }' '// test-only: end' > build-logic/src/main/kotlin/JUnitPlugin.kt
}
check marked_new_file ""

# Markers put around wiring that was already there: nothing publishes.
change_marking_existing() {
  sed -i -e 's|^  tasks.withType<Test>().configureEach {$|  // test-only: begin\n&|' -e 's|^  }$|&\n  // test-only: end|' build-logic/src/main/kotlin/TestConventions.kt
}
check marking_existing ""

# The one-line JUnit choice going, with its import: nothing publishes.
change_junit_line() {
  sed -i -e '/useJUnit()/d' build-logic/src/main/kotlin/TestConventions.kt
}
check junit_line ""

# A catalog entry only a test-only region uses: nothing publishes.
change_marked_catalog() {
  sed -i 's/junit-bom = "6.0.0"/junit-bom = "6.1.0"/' gradle/libs.versions.toml
}
check marked_catalog ""

# Test wiring changed outside the markers: everything publishes.
change_unmarked_edit() {
  sed -i 's/"history", "true"/"history", "false"/' build-logic/src/main/kotlin/TestConventions.kt
}
check unmarked_edit "${ALL}"

# A test-only edit beside a real one: everything publishes.
change_marked_and_code() {
  sed -i 's/"testImplementation"/"testRuntimeOnly"/' build-logic/src/main/kotlin/TestConventions.kt && echo 'val x = 1' >> build-logic/src/main/kotlin/TestConventions.kt
}
check marked_and_code "${ALL}"

# A region with no end: everything publishes.
change_marked_unclosed() {
  printf '%s\n' '// test-only: begin' 'val x = 1' >> build-logic/src/main/kotlin/TestConventions.kt
}
check marked_unclosed "${ALL}"

# A region that sets compiler options: everything publishes.
change_marked_compiler() {
  printf '%s\n' '// test-only: begin' 'fun flags() = compilerOptions.add("-X")' '// test-only: end' >> build-logic/src/main/kotlin/TestConventions.kt
}
check marked_compiler "${ALL}"

# A region that adds a dependency modules ship: everything publishes.
change_marked_dependency() {
  printf '%s\n' '// test-only: begin' 'fun dep() = add("implementation", "okio")' '// test-only: end' >> build-logic/src/main/kotlin/TestConventions.kt
}
check marked_dependency "${ALL}"

# A region that adds a dependency of test fixtures, which are published: everything publishes.
change_marked_test_fixtures() {
  printf '%s\n' '// test-only: begin' 'fun dep() = add("testFixturesImplementation", "okio")' '// test-only: end' >> build-logic/src/main/kotlin/TestConventions.kt
}
check marked_test_fixtures "${ALL}"

# A marked region's line added again outside the markers: everything publishes.
change_marked_line_elsewhere() {
  sed -n 's/^fun junit(/&/p' build-logic/src/main/kotlin/TestConventions.kt > line.tmp && cat line.tmp >> build-logic/src/main/kotlin/TestConventions.kt && rm line.tmp
}
check marked_line_elsewhere "${ALL}"

# A region that splits a block: everything publishes.
change_marked_unbalanced() {
  printf '%s\n' '// test-only: begin' 'fun open() {' '// test-only: end' '}' >> build-logic/src/main/kotlin/TestConventions.kt
}
check marked_unbalanced "${ALL}"

# Code moved out of a region: everything publishes.
change_code_moved_out() {
  sed -i -e '/^\/\/ test-only: /d' -e 's/"testImplementation"/"api"/' build-logic/src/main/kotlin/TestConventions.kt
}
check code_moved_out "${ALL}"

# A test framework's plugin, marked, on build-logic's class path: nothing publishes.
change_marked_framework_plugin() {
  printf '%s\n' '// test-only: begin' 'dependencies { implementation("de.infix.testBalloon:plugin:1") }' '// test-only: end' >> build-logic/build.gradle.kts
}
check marked_framework_plugin ""

# Any other plugin there, marked or not: everything publishes.
change_marked_other_plugin() {
  printf '%s\n' '// test-only: begin' 'dependencies { implementation("com.android.tools.build:gradle:9") }' '// test-only: end' >> build-logic/build.gradle.kts
}
check marked_other_plugin "${ALL}"

# A module's build script gaining a test framework and a test dependency: nothing publishes.
change_module_wiring() {
  printf '%s\n' 'alias(libs.plugins.testballoon)' 'testImplementation(kotlin("test"))' 'commonTestImplementation(libs.okio)' >> alpha/build.gradle.kts
}
check module_wiring ""

# A one-line dependencies block naming only a test dependency: nothing publishes.
change_module_test_block() {
  echo 'dependencies { testImplementation(libs.junit) }' >> alpha/build.gradle.kts
}
check module_test_block ""

# The same beside a dependency the module ships: it publishes.
change_module_wiring_and_code() {
  printf '%s\n' 'testImplementation(kotlin("test"))' 'implementation(kotlin("reflect"))' >> alpha/build.gradle.kts
}
check module_wiring_and_code "alpha beta"

# A dependency of test fixtures, which are published: it publishes.
change_module_test_fixtures_dependency() {
  echo 'testFixturesImplementation(kotlin("test"))' >> alpha/build.gradle.kts
}
check module_test_fixtures_dependency "alpha beta"

if [ "${failures}" -gt 0 ]; then
  echo "${failures} failure(s)" >&2
  exit 1
fi
echo "all maven-publish-plan cases passed"
