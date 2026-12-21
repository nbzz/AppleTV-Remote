package dev.atvremote.protocol

import dev.atvremote.protocol.companion.CompanionClient
import dev.atvremote.protocol.companion.FrameType
import dev.atvremote.protocol.companion.MediaControl
import dev.atvremote.protocol.companion.ProtocolException
import dev.atvremote.protocol.opack.Opack
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.*
import kotlin.test.*

class CompanionHealthTest {
    private suspend fun withPeer(
        reply: (DataInputStream, DataOutputStream) -> Unit,
        test: suspend (CompanionClient) -> Unit,
    ) = coroutineScope {
        val loopback = InetAddress.getLoopbackAddress()
        ServerSocket(0, 1, loopback).use { server ->
            server.soTimeout = 4000
            val peer = launch(Dispatchers.IO) {
                server.accept().use { socket ->
                    socket.soTimeout = 4000
                    reply(DataInputStream(socket.getInputStream()), DataOutputStream(socket.getOutputStream()))
                }
            }
            val client = CompanionClient(loopback.hostAddress, server.localPort, this)
            try {
                client.connect()
                withTimeout(5000) { test(client) }
            } finally {
                client.close()
                peer.join()
            }
        }
    }

    @Test fun volumeUnavailableIsStillALiveResponse() = runBlocking {
        withPeer({ input, output ->
            val header = input.readInt()
            assertEquals(FrameType.E_OPACK.value, header ushr 24)
            val request = Opack.unpack(ByteArray(header and 0xFFFFFF).also { input.readFully(it) }) as Map<*, *>
            assertEquals("_mcc", request["_i"])
            assertEquals(MediaControl.GET_VOLUME.code.toLong(), (request["_c"] as Map<*, *>)["_mcc"])
            val reply = Opack.pack(mapOf("_t" to 3L, "_x" to request["_x"], "_em" to "unsupported"))
            output.writeInt((FrameType.E_OPACK.value shl 24) or reply.size)
            output.write(reply)
            output.flush()
        }) { it.probe() }
    }

    @Test fun eofClearsConnectedFlag() = runBlocking {
        withPeer({ _, _ -> }) { client ->
            while (client.isConnected) delay(5)
            assertFalse(client.isConnected)
        }
    }

    @Test fun silentPeerFailsWithinWakeProbeBudget() = runBlocking {
        withPeer({ input, _ ->
            while (input.read() >= 0) { /* leave the connection open without replying */ }
        }) { client ->
            assertFailsWith<ProtocolException> { client.probe() }
        }
    }
}
