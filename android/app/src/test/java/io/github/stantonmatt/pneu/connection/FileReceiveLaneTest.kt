package io.github.stantonmatt.pneu.connection

import com.google.gson.JsonParser
import io.github.stantonmatt.pneu.features.*
import io.github.stantonmatt.pneu.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.net.*
import java.util.concurrent.locks.LockSupport

class FileReceiveLaneTest {
    private val id="a".repeat(32)
    private fun control(type:Type)=Frame.Control(type,json("transfer_id" to id))
    @Test fun fullLaneSuspendsTheReaderKeepsOrderAndStaysBounded()=runBlocking<Unit> {
        val lane=FileReceiveLane()
        fun chunk(n:Int)=Frame.Chunk(id,n.toLong(),byteArrayOf(0))
        // No worker runs yet: storage is stalled. A control behind eight chunks still passes.
        withTimeout(1000) {repeat(8) {lane.offer(chunk(it))};lane.offer(control(Type.CANCEL))}
        val reader=launch(start=CoroutineStart.UNDISPATCHED) {lane.offer(chunk(8));while(true)lane.offer(control(Type.CANCEL))}
        assertTrue("The ninth chunk waits for storage",reader.isActive)
        repeat(8) {assertEquals(it.toLong(),(lane.receive() as Frame.Chunk).offset)}
        assertEquals(Type.CANCEL,(lane.receive() as Frame.Control).type)
        yield()
        assertTrue("A flood of controls waits too",reader.isActive)
        // Ending the session releases a suspended reader.
        withTimeout(1000) {reader.cancelAndJoin()};lane.close()
        assertEquals(8L,(lane.receive() as Frame.Chunk).offset)
        var controls=0
        try {while(true) {lane.receive();controls++}}catch(_:ClosedReceiveChannelException) {}
        assertEquals(10,controls)
    }
    /** The connection's reader, lane and worker over real TCP, fed at Wi-Fi speed while the
     * disk pauses at every 4 MiB checkpoint. The pause must slow the sender, never cost the file. */
    @Test fun storagePausesSlowTheSenderInsteadOfLosingTheFile()=runBlocking<Unit>(Dispatchers.IO) {
        val lost=listOf(25 to listOf(60L,100L,160L),50 to listOf(30L,60L,100L),100 to listOf(15L,30L,60L)).flatMap {(speed,pauses)->
            pauses.mapNotNull {pause->transfer(speed,pause).takeIf {it.type!=Type.ACK}?.let {"$speed MB/s with $pause ms pauses: ${it.body["code"]}"}}
        }
        assertEquals(emptyList<String>(),lost)
    }
    private suspend fun transfer(megabytesPerSecond:Int,pauseMillis:Long):Frame.Control=coroutineScope {
        val data=ByteArray(32*CHUNK_SIZE)
        val meta=ReceivedMetadata(id,"video.mp4","video/mp4",data.size.toLong(),sha256(data),"file",123)
        val machine=FileReceiveMachine(ReceiveBackend {ReceiveAdmission(sink=object:ReceiveSink {
            private var pending=0L
            override fun write(bytes:ByteArray) {pending+=bytes.size;if(pending>=ReceiveSpool.CHECKPOINT_BYTES) {pending=0;Thread.sleep(pauseMillis)}}
            override fun seal() {}
            override suspend fun commit()=ReceiveReply()
            override suspend fun abort() {}
        })})
        val lane=FileReceiveLane()
        machine.begin(JsonParser.parseString(meta.canonical).asJsonObject)
        ServerSocket(0,1,InetAddress.getLoopbackAddress()).use {server->
            launch {Socket(server.inetAddress,server.localPort).use {socket->
                val out=BufferedOutputStream(socket.getOutputStream(),CHUNK_SIZE+64);val start=System.nanoTime()
                for(offset in data.indices step CHUNK_SIZE) {
                    Protocol.write(out,Frame.Chunk(id,offset.toLong(),data.copyOfRange(offset,offset+CHUNK_SIZE)));out.flush()
                    val due=start+(offset+CHUNK_SIZE)*1000L/megabytesPerSecond
                    while(System.nanoTime()<due)LockSupport.parkNanos(due-System.nanoTime())
                }
                Protocol.write(out,control(Type.FILE_END));out.flush()
            }}
            server.accept().use {socket->
                val reply=async {
                    var frame=lane.receive()
                    while(frame is Frame.Chunk) {machine.chunk(frame);frame=lane.receive()}
                    machine.end(id)
                }
                val input=BufferedInputStream(socket.getInputStream(),CHUNK_SIZE)
                do {val frame=Protocol.read(input);lane.offer(frame)}while(frame is Frame.Chunk)
                withTimeout(10000) {reply.await()}
            }
        }
    }
}
