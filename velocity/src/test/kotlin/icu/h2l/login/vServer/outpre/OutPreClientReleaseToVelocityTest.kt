/*
 * This file is part of HyperZoneLogin, licensed under the GNU Affero General Public License v3.0 or later.
 *
 * Copyright (C) ksqeib (庆灵) <ksqeib@qq.com>
 * Copyright (C) contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 *
 */

package icu.h2l.login.vServer.outpre

import com.velocitypowered.api.network.ProtocolVersion
import com.velocitypowered.proxy.VelocityServer
import com.velocitypowered.proxy.connection.MinecraftConnection
import com.velocitypowered.proxy.connection.client.ConnectedPlayer
import com.velocitypowered.proxy.network.Connections
import com.velocitypowered.proxy.protocol.ProtocolUtils
import com.velocitypowered.proxy.protocol.StateRegistry
import com.velocitypowered.proxy.protocol.netty.MinecraftDecoder
import com.velocitypowered.proxy.protocol.netty.MinecraftEncoder
import com.velocitypowered.proxy.protocol.netty.MinecraftVarintLengthEncoder
import com.velocitypowered.proxy.protocol.packet.chat.ChatType
import com.velocitypowered.proxy.protocol.packet.chat.ComponentHolder
import com.velocitypowered.proxy.protocol.packet.chat.SystemChatPacket
import com.velocitypowered.proxy.protocol.packet.config.FinishedUpdatePacket
import com.velocitypowered.proxy.protocol.packet.config.StartUpdatePacket
import icu.h2l.login.vServer.outpre.handler.bridge.OutPreClientBridgeSessionHandler
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import io.netty.buffer.ByteBuf
import io.netty.channel.Channel
import io.netty.channel.ChannelFuture
import io.netty.channel.ChannelPipeline
import io.netty.channel.EventLoop
import io.netty.channel.embedded.EmbeddedChannel
import net.kyori.adventure.text.Component
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OutPreClientReleaseToVelocityTest {

    @Test
    fun `waiting area release switches encoder and installs play queue before client ack`() {
        val fixture = createFixture(configMode = false, awaitingBridgeConfigAck = false)
        var released = false
        fixture.handler.releaseToVelocity(fixture.server) { released = true }

        assertFalse(released, "release callback must wait for the client configuration acknowledgement")
        assertTrue(
            fixture.connection.pendingConfigurationSwitch,
            "marking pendingConfigurationSwitch keeps Velocity's config-switch state consistent",
        )
        verifyOrder {
            fixture.connection.write(StartUpdatePacket.INSTANCE)
            fixture.encoder.setState(StateRegistry.CONFIG)
            fixture.connection.flush()
        }

        assertTrue(fixture.handler.handle(FinishedUpdatePacket.INSTANCE))
        assertTrue(released, "client ack must complete the release callback")
        assertFalse(
            fixture.connection.pendingConfigurationSwitch,
            "pendingConfigurationSwitch must be cleared once the ack has been consumed",
        )
        verify {
            fixture.connection.setActiveSessionHandler(StateRegistry.CONFIG, any())
        }
    }

    @Test
    fun `release during bridge config waits for limbo config ack before StartConfiguration`() {
        val fixture = createFixture(configMode = true, awaitingBridgeConfigAck = true)
        var released = false
        fixture.handler.releaseToVelocity(fixture.server) { released = true }

        assertFalse(released)
        verify(exactly = 0) {
            fixture.connection.write(StartUpdatePacket.INSTANCE)
        }

        // 客户端确认等待区桥接侧的 configuration 完成。
        assertTrue(fixture.handler.handle(FinishedUpdatePacket.INSTANCE))
        assertFalse(released, "limbo config ack must not complete the Velocity release")
        verify(exactly = 1) {
            fixture.bridge.completeConfigurationFromClientAck()
        }
        verify(exactly = 1) {
            fixture.connection.write(StartUpdatePacket.INSTANCE)
        }
        assertTrue(fixture.connection.pendingConfigurationSwitch)
        verify {
            fixture.encoder.setState(StateRegistry.CONFIG)
        }

        // 客户端确认 StartConfiguration。
        assertTrue(fixture.handler.handle(FinishedUpdatePacket.INSTANCE))
        assertTrue(released)
        assertFalse(fixture.connection.pendingConfigurationSwitch)
        verify {
            fixture.connection.setActiveSessionHandler(StateRegistry.CONFIG, any())
        }
    }

    @Test
    fun `failed StartConfiguration write closes connection instead of arming config switch`() {
        val fixture = createFixture(configMode = false, awaitingBridgeConfigAck = false)
        val failedFuture = mockk<ChannelFuture>(relaxed = true)
        every { failedFuture.isDone } returns true
        every { failedFuture.isSuccess } returns false
        every { failedFuture.cause() } returns IllegalStateException("write failed")
        every { fixture.connection.write(any()) } returns failedFuture

        var released = false
        fixture.handler.releaseToVelocity(fixture.server) { released = true }

        assertFalse(released)
        assertFalse(fixture.connection.pendingConfigurationSwitch)
        verify(exactly = 0) {
            fixture.encoder.setState(any())
        }
        verify {
            fixture.connection.close(true)
        }
    }

    @Test
    fun `production release path queues play packets until returning to play across supported versions`() {
        for (version in listOf(
            ProtocolVersion.MINECRAFT_26_2,
            ProtocolVersion.MINECRAFT_26_3,
            ProtocolVersion.MINECRAFT_26_4,
        )) {
            assertReleasePathQueuesPlayPackets(version)
        }
    }

    private fun assertReleasePathQueuesPlayPackets(version: ProtocolVersion) {
        val channel = EmbeddedChannel()
        channel.pipeline().addLast(Connections.FRAME_ENCODER, MinecraftVarintLengthEncoder.INSTANCE)
        channel.pipeline().addLast(
            Connections.MINECRAFT_DECODER,
            MinecraftDecoder(ProtocolUtils.Direction.CLIENTBOUND),
        )
        channel.pipeline().addLast(Connections.MINECRAFT_ENCODER, MinecraftEncoder(ProtocolUtils.Direction.CLIENTBOUND))

        val connection = MinecraftConnection(channel, mockk<VelocityServer>(relaxed = true))
        connection.setProtocolVersion(version)
        connection.setState(StateRegistry.PLAY)

        val player = mockk<ConnectedPlayer>(relaxed = true)
        every { player.connection } returns connection
        every { player.protocolVersion } returns version

        val bridge = mockk<OutPreBackendBridge>(relaxed = true)
        every { bridge.isAwaitingClientConfigurationAck() } returns false

        val handler = OutPreClientBridgeSessionHandler(player, bridge, configMode = false)
        var released = false
        handler.releaseToVelocity(mockk<VelocityServer>(relaxed = true)) { released = true }
        channel.runPendingTasks()

        assertFalse(released)
        assertTrue(connection.pendingConfigurationSwitch)

        val playRegistry = StateRegistry.PLAY.getProtocolRegistry(ProtocolUtils.Direction.CLIENTBOUND, version)
        val startUpdateId = playRegistry.getPacketId(StartUpdatePacket.INSTANCE)
        val chat = SystemChatPacket(
            ComponentHolder(version, Component.text("login success")),
            ChatType.SYSTEM,
        )
        val systemChatId = playRegistry.getPacketId(chat)
        if (version == ProtocolVersion.MINECRAFT_26_2) {
            assertEquals(121, systemChatId, "26.2 SystemChat is the id 121 reported in issue #57")
        }

        assertEquals(
            listOf(startUpdateId),
            drainFramePacketIds(channel),
            "only StartConfiguration may be emitted before config completes ($version)",
        )
        // 模拟 /login 成功后在切换窗口内异步发送的 SystemChat。
        connection.write(chat)
        assertEquals(
            emptyList<Int>(),
            drainFramePacketIds(channel),
            "PLAY packet written during switch must be queued, not leaked into CONFIG ($version)",
        )

        // 配置完成回到 PLAY 后再冲刷缓存的 PLAY 包。
        connection.setState(StateRegistry.PLAY)
        assertEquals(
            listOf(systemChatId),
            drainFramePacketIds(channel),
            "queued SystemChat must be flushed with PLAY id after returning to PLAY ($version)",
        )
        assertNull(channel.readOutbound())
        channel.finishAndReleaseAll()
    }

    private fun drainFramePacketIds(channel: EmbeddedChannel): List<Int> {
        val ids = ArrayList<Int>()
        while (true) {
            val header = channel.readOutbound<ByteBuf>() ?: break
            val length: Int
            try {
                length = readVarInt(header)
            } finally {
                header.release()
            }
            val payload = channel.readOutbound<ByteBuf>() ?: break
            try {
                assertEquals(length, payload.readableBytes(), "frame length must match payload")
                ids += readVarInt(payload) // packet id
            } finally {
                payload.release()
            }
        }
        return ids
    }

    private fun readVarInt(buf: ByteBuf): Int {
        var value = 0
        var shift = 0
        while (true) {
            val current = buf.readUnsignedByte().toInt()
            value = value or ((current and 0x7F) shl shift)
            if ((current and 0x80) == 0) {
                return value
            }
            shift += 7
        }
    }

    private fun createFixture(
        configMode: Boolean,
        awaitingBridgeConfigAck: Boolean,
    ): Fixture {
        val eventLoop = mockk<EventLoop>()
        every { eventLoop.execute(any()) } answers { firstArg<Runnable>().run() }

        val connection = mockk<MinecraftConnection>(relaxed = true)
        val channel = mockk<Channel>(relaxed = true)
        val pipeline = mockk<ChannelPipeline>(relaxed = true)
        val encoder = mockk<MinecraftEncoder>(relaxed = true)
        val writeFuture = mockk<ChannelFuture>(relaxed = true)
        every { writeFuture.isDone } returns false
        every { connection.write(any()) } returns writeFuture
        every { connection.channel } returns channel
        every { connection.isClosed } returns false
        every { connection.eventLoop() } returns eventLoop
        every { channel.pipeline() } returns pipeline
        every { pipeline.get(MinecraftEncoder::class.java) } returns encoder

        val player = mockk<ConnectedPlayer>(relaxed = true)
        every { player.connection } returns connection
        every { player.protocolVersion } returns ProtocolVersion.MINECRAFT_26_2

        val bridge = mockk<OutPreBackendBridge>(relaxed = true)
        every { bridge.isAwaitingClientConfigurationAck() } returns awaitingBridgeConfigAck

        val server = mockk<VelocityServer>(relaxed = true)
        val handler = OutPreClientBridgeSessionHandler(player, bridge, configMode)
        return Fixture(connection, encoder, player, bridge, server, handler)
    }

    private data class Fixture(
        val connection: MinecraftConnection,
        val encoder: MinecraftEncoder,
        val player: ConnectedPlayer,
        val bridge: OutPreBackendBridge,
        val server: VelocityServer,
        val handler: OutPreClientBridgeSessionHandler,
    )
}
