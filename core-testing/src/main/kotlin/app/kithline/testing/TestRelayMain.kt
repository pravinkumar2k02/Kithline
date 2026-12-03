package app.kithline.testing

/**
 * Runs the test relay on its own, for trying debug builds without touching public relays. An Android
 * emulator reaches it at `ws://10.0.2.2:<port>/`.
 */
fun main(args: Array<String>) {
    val relay = TestRelay(args.firstOrNull()?.toInt() ?: 7447)
    println("Test relay listening at ${relay.url}")
    Thread.currentThread().join()
}
