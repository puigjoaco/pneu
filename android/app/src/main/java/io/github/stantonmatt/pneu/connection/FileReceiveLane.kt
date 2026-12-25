package io.github.stantonmatt.pneu.connection

import io.github.stantonmatt.pneu.protocol.Frame
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore

/** Eight queued chunks (2 MiB); three control slots let BEGIN, END and CANCEL
 * pass a saturated stream. A full lane suspends the socket reader, so TCP slows
 * the sender. It has no limit of its own: a stall past the PONG or file-progress
 * deadline closes the connection for retry, which keeps the partial file. */
internal class FileReceiveLane {
    private val frames=Channel<Frame>(11)
    private val chunks=Semaphore(8)
    suspend fun offer(frame:Frame) {
        if(frame is Frame.Chunk)chunks.acquire()
        frames.send(frame)
    }
    suspend fun receive():Frame=frames.receive().also {if(it is Frame.Chunk)chunks.release()}
    fun close() {frames.close()}
}
