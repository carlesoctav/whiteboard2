package com.whiteboard2.desktop

import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.FileChannel
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.concurrent.thread

/** Two windows on the same notes would overwrite each other, and only one can have the network ports. */
class SingleInstance private constructor(
    /** Holds the lock as long as it is open. The system lets go of it when the app ends in any way. */
    private val lock: FileChannel,
    private val calls: ServerSocketChannel?,
) : AutoCloseable {
    @Volatile
    private var isCalled = false
    private var onCalled: (() -> Unit)? = null

    /** [action] runs on another thread each time the app is started again, also for a start before this. */
    @Synchronized
    fun onStartedAgain(action: () -> Unit) {
        onCalled = action
        if (isCalled) action()
        isCalled = false
    }

    @Synchronized
    private fun called() {
        onCalled?.invoke() ?: run { isCalled = true }
    }

    private fun listen() {
        val calls = calls ?: return
        thread(isDaemon = true, name = "single-instance") {
            while (calls.isOpen) {
                try {
                    calls.accept().close()
                } catch (_: IOException) {
                    continue
                }
                called()
            }
        }
    }

    override fun close() {
        calls?.close()
        lock.close()
    }

    companion object {
        /** Null when the app already runs with the notes in [root]. That one is then asked to show itself. */
        fun start(root: Path): SingleInstance? {
            Files.createDirectories(root)
            val address = UnixDomainSocketAddress.of(root.resolve("desktop.sock"))
            val lock = FileChannel.open(root.resolve("desktop.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            if (lock.tryLock() == null) {
                lock.close()
                call(address)
                return null
            }
            // Left over when the app was killed. Without the socket the app still works, it only can't be called.
            val calls = try {
                Files.deleteIfExists(address.path)
                ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(address)
            } catch (_: IOException) {
                null
            }
            return SingleInstance(lock, calls).apply { listen() }
        }

        /** The other one can be so new that it doesn't listen yet. */
        private fun call(address: UnixDomainSocketAddress) {
            repeat(20) {
                try {
                    SocketChannel.open(address).close()
                    return
                } catch (_: IOException) {
                    Thread.sleep(100)
                }
            }
        }
    }
}
