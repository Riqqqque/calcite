# Java adapter tests

Run these commands from `bridge/` with Python 3.11 or newer and JDK 21. Set `JDK` to the JDK home and `GEYSER` to the same preview JAR used by `package.py`. The runner checks its SHA-256 before compiling anything.

```sh
python -I -B test/run.py --jdk "$JDK" --geyser "$GEYSER"
```

To test a packaged adapter, set `IDENTITY` to its JAR and use the same JDK build that produced it.

```sh
python -I -B test/run.py --jdk "$JDK" --geyser "$GEYSER" --identity "$IDENTITY"
```

The second command compares the entire JAR entry list and every class byte with a fresh compilation. It then runs the tests against the JAR. ZIP timestamps and compression settings can differ between platforms.

The login tests exercise the real protocol library over in-process Netty channels. Each compressed pair includes a control that forces configuration traffic to arrive before compression is ready. The control must reproduce the race. With the login gate enabled, every pair must receive the expected packets in order.

The remaining tests cover chat framing, masks, cancellation, acknowledgements, failed delivery, disconnects and reconnects. The runner compiles the Geyser endpoints in `fixtures/` separately and uses them only for the delivery and login suites. All class output stays in a temporary directory. The tests use no accounts or network connections and do not exercise native plugin loading or a real Bedrock client.
