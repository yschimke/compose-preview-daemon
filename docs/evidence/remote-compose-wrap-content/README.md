# Remote Compose previews wrap to their content

One `RemoteText`, replayed by the default (embedded) player through `RenderEngine` at density 2, for
three ways `@Preview` can size it. The frames are `RemoteComposeWrapRenderTest`'s, on a white
background and scaled down together.

- [`before.png`](before.png): an unset axis came out at the 400×800dp sandbox.
- [`after.png`](after.png): an unset axis wraps. The `device` frame is byte-identical.
