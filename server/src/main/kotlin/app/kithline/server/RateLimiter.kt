package app.kithline.server

import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import redis.clients.jedis.JedisPooled

/** Fixed-window counters. Keys never contain phone numbers or other secrets. */
interface RateLimiter : AutoCloseable {
    fun tryAcquire(key: String, limit: Int, windowSeconds: Long): Boolean
    override fun close() {}
}

fun RateLimiter.require(key: String, limit: Int, windowSeconds: Long) {
    if (!tryAcquire(key, limit, windowSeconds)) tooMany()
}

class MemoryRateLimiter(private val clock: Clock = Clock.systemUTC()) : RateLimiter {
    private class Window(val endsAt: Long, var count: Int)

    private val windows = ConcurrentHashMap<String, Window>()
    private var calls = 0

    override fun tryAcquire(key: String, limit: Int, windowSeconds: Long): Boolean {
        val now = clock.millis()
        if (++calls % 1000 == 0) windows.entries.removeIf { it.value.endsAt <= now }
        var allowed = false
        windows.compute("$key/$windowSeconds") { _, existing ->
            val window = existing?.takeIf { it.endsAt > now } ?: Window(now + windowSeconds * 1000, 0)
            if (window.count < limit) {
                window.count++
                allowed = true
            }
            window
        }
        return allowed
    }
}

/** Shared counters for deployments that run more than one server process or restart often. */
class RedisRateLimiter(url: String) : RateLimiter {
    private val redis = JedisPooled(url)

    override fun tryAcquire(key: String, limit: Int, windowSeconds: Long): Boolean {
        val redisKey = "kl:rate:$windowSeconds:$key"
        val count = redis.incr(redisKey)
        if (count == 1L) redis.expire(redisKey, windowSeconds)
        return count <= limit
    }

    override fun close() = redis.close()
}
