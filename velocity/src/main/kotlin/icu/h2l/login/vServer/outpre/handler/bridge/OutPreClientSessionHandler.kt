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

package icu.h2l.login.vServer.outpre.handler.bridge

import com.velocitypowered.api.network.ProtocolVersion
import com.velocitypowered.proxy.VelocityServer
import com.velocitypowered.proxy.connection.MinecraftConnection
import com.velocitypowered.proxy.connection.MinecraftSessionHandler
import com.velocitypowered.proxy.connection.client.ClientConfigSessionHandler
import com.velocitypowered.proxy.connection.client.ConnectedPlayer
import com.velocitypowered.proxy.protocol.MinecraftPacket
import com.velocitypowered.proxy.protocol.ProtocolUtils
import com.velocitypowered.proxy.protocol.StateRegistry
import com.velocitypowered.proxy.protocol.packet.*
import com.velocitypowered.proxy.protocol.packet.chat.ChatAcknowledgementPacket
import com.velocitypowered.proxy.protocol.packet.chat.PlayerChatCompletionPacket
import com.velocitypowered.proxy.protocol.packet.chat.keyed.KeyedPlayerChatPacket
import com.velocitypowered.proxy.protocol.packet.chat.keyed.KeyedPlayerCommandPacket
import com.velocitypowered.proxy.protocol.packet.chat.legacy.LegacyChatPacket
import com.velocitypowered.proxy.protocol.packet.chat.session.SessionPlayerChatPacket
import com.velocitypowered.proxy.protocol.packet.chat.session.SessionPlayerCommandPacket
import com.velocitypowered.proxy.protocol.packet.chat.session.UnsignedPlayerCommandPacket
import com.velocitypowered.proxy.protocol.packet.config.CodeOfConductAcceptPacket
import com.velocitypowered.proxy.protocol.packet.config.FinishedUpdatePacket
import com.velocitypowered.proxy.protocol.packet.config.KnownPacksPacket
import com.velocitypowered.proxy.protocol.packet.config.StartUpdatePacket
import com.velocitypowered.proxy.protocol.netty.MinecraftEncoder
import com.velocitypowered.proxy.protocol.util.PluginMessageUtil
import icu.h2l.login.compat.VelocityConfigSwitchCompatibilityProvider
import icu.h2l.login.inject.network.NettyReflectionHelper.reflectedTeardown
import icu.h2l.login.manager.HyperChatCommandManagerImpl
import icu.h2l.login.vServer.outpre.OutPreBackendBridge
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.Logger

private val logger: Logger = LogManager.getLogger(OutPreClientBridgeSessionHandler::class.java)

/**
 * 等待区桥接的客户端会话处理器。
 *
 * @HZL-COMPAT[26.4]
 * 放行回 Velocity 时，写出 StartConfiguration 后必须立刻把出站编码器切到 CONFIG 并挂载
 * 配置切换队列（对应 Velocity `ConnectedPlayer#switchToConfigState` 的时序）。
 * 升级 Velocity 时必须核对 `pendingConfigurationSwitch` 与
 * `VelocityConfigSwitchCompatibility` 两个 Provider 的语义是否保持不变。
 */
open class OutPreClientBridgeSessionHandlerLogic(
    protected val player: ConnectedPlayer,
    protected val bridge: OutPreBackendBridge,
    initialConfigMode: Boolean,
) {
    private var deferredBrandChannel: String? = null
    private var deferredBrandMessage: String? = null
    @Volatile
    private var waitingAreaCommandsSent = false
    @Volatile
    protected var releaseToVelocityCallback: (() -> Unit)? = null
    @Volatile
    protected var releaseToVelocityInProgress = false
    @Volatile
    protected var releaseRequested = false
    @Volatile
    protected var configMode: Boolean = initialConfigMode

    protected val queue = OutPreBridgePacketQueue(
        bridge = bridge,
        clientEventLoop = player.connection.eventLoop(),
        onPhaseAdvanced = { maybeSendWaitingAreaCommands(force = false) },
    )

    protected fun activeClientPhase(): OutPreBackendBridge.Phase {
        return if (configMode) OutPreBackendBridge.Phase.CONFIG else OutPreBackendBridge.Phase.PLAY_READY
    }

    // ---- 等待区命令 ----

    protected fun maybeSendWaitingAreaCommands(force: Boolean) {
        if ((!force && waitingAreaCommandsSent)
            || configMode
            || bridge.phase() != OutPreBackendBridge.Phase.PLAY_READY
            || player.protocolVersion.lessThan(ProtocolVersion.MINECRAFT_1_13)
        ) {
            return
        }
        waitingAreaCommandsSent = true
        player.connection.write(HyperChatCommandManagerImpl.createAvailableCommandsPacket(player))
        player.connection.flush()
    }

    fun refreshWaitingAreaCommands(force: Boolean = false) {
        player.connection.eventLoop().execute {
            if (force) {
                waitingAreaCommandsSent = false
            }
            maybeSendWaitingAreaCommands(force)
        }
    }

    protected fun handleWaitingAreaInput(rawInput: String): Boolean {
        HyperChatCommandManagerImpl.executeChat(player, rawInput)
        return true
    }

    // ---- 释放到 Velocity ----

    fun releaseToVelocity(server: VelocityServer, onReleased: () -> Unit) {
        player.connection.eventLoop().execute {
            if (releaseRequested) {
                return@execute
            }
            releaseRequested = true
            if (player.protocolVersion.lessThan(ProtocolVersion.MINECRAFT_1_20_2)) {
//                player.connection.setActiveSessionHandler(
//                    StateRegistry.PLAY,
//                    NettyReflectionHelper.createInitialConnectSessionHandler(player, server)
//                )
                player.connection.state= StateRegistry.PLAY
                onReleased()
                return@execute
            }

            if (shouldReleaseDirectlyToVelocityConfig(
                    configMode = configMode,
                    bridgeAwaitingClientConfigurationAck = bridge.isAwaitingClientConfigurationAck(),
                )
            ) {
                configMode = false
                player.connection.setActiveSessionHandler(
                    StateRegistry.CONFIG,
                    ClientConfigSessionHandler(server, player)
                )
                onReleased()
                return@execute
            }

            releaseToVelocityInProgress = true
            releaseToVelocityCallback = {
                releaseToVelocityInProgress = false
                configMode = false
                player.connection.setActiveSessionHandler(
                    StateRegistry.CONFIG,
                    ClientConfigSessionHandler(server, player)
                )
                // 官方 4.4.1 保留该标志，CTD 在 ClientPlaySessionHandler 消费确认后会复位；
                // 这里由自定义 handler 消费确认，因此在进入 CONFIG 后显式复位，避免残留。
                player.connection.pendingConfigurationSwitch = false
                onReleased()
            }
            if (configMode) {
                // 防御分支：当前 BridgeWaitingAreaJoinSession.release() 会先 closeInitialSession()
                // 断开 bridge，使 isAwaitingClientConfigurationAck() 变为 false，通常走上方直接
                // 切换到 Velocity CONFIG 的路径。若未来调用顺序变化导致此处仍未完成桥接 CONFIG，
                // 立即写 StartUpdatePacket 会被出站队列缓存并在随后切换 PLAY 时冲刷，可能落在
                // 客户端进入 CONFIG 之后；因此延后到 handle(FinishedUpdatePacket) 完成桥接配置
                // 切换、连接真正回到 PLAY 后再发送 StartUpdate 并立刻武装出站状态。
                return@execute
            }
            sendStartUpdateAndArmConfigSwitch()
        }
    }

    /**
     * 向客户端发送 StartConfiguration 并立刻切换到“配置中”的出站状态。
     *
     * 与 Velocity 的 `ConnectedPlayer.switchToConfigState` 保持一致：
     * 客户端收到 StartConfiguration 后会立即把协议状态切换为 CONFIG。
     * 在等待客户端确认（FinishedUpdate）的窗口内，服务端连接仍处于 PLAY 状态，
     * 如果此时通过 `player.sendMessage` 等途径写出 PLAY 包（例如异步登录命令返回的
     * SystemChat，26.2 协议包 id 为 0x79/121），客户端会以 CONFIG 状态解码该包并报
     * "Received unknown packet id 121" 后断开（issue #57）。
     *
     * 因此写出 StartConfiguration 后必须立刻：
     * 1. 标记 pendingConfigurationSwitch；
     * 2. 把出站编码器切到 CONFIG；
     * 3. 安装配置切换队列处理器，把窗口内的 PLAY 包缓存到重新进入 PLAY 后再发送
     *    （official / CTD 的具体差异见 [VelocityConfigSwitchCompatibilityProvider]）。
     */
    protected fun sendStartUpdateAndArmConfigSwitch() {
        val connection = player.connection
        if (connection.isClosed) {
            return
        }
        val encoder = connection.channel.pipeline().get(MinecraftEncoder::class.java)
        if (encoder == null) {
            logger.error(
                "Cannot switch client {} to configuration: MinecraftEncoder is missing in pipeline",
                player.username,
            )
            connection.close(true)
            return
        }
        val writeFuture = connection.write(StartUpdatePacket.INSTANCE) ?: return
        if (writeFuture.isDone && !writeFuture.isSuccess) {
            reportStartUpdateWriteFailure(connection, writeFuture.cause())
            return
        }
        connection.pendingConfigurationSwitch = true
        // 注意：这里只切出站 encoder，不能提前把入站 decoder 切到 CONFIG。
        // 客户端收到 StartConfiguration 后仍在 PLAY 状态回复 ServerboundConfigurationAcknowledged
        // （Velocity 在 PLAY serverbound 注册表中将其映射为 FinishedUpdatePacket），
        // 若提前切到 CONFIG，该确认包会按 CONFIG id 解码而失败；入站 decoder 在收到确认后
        // 由 setActiveSessionHandler(CONFIG, ...) 统一切换，与官方 switchToConfigState 一致。
        encoder.setState(StateRegistry.CONFIG)
        VelocityConfigSwitchCompatibilityProvider.current.installConfigurationSwitchQueueHandlers(connection)
        connection.flush()
        writeFuture.addListener { future ->
            if (!future.isSuccess) {
                reportStartUpdateWriteFailure(connection, future.cause())
            }
        }
    }

    private fun reportStartUpdateWriteFailure(connection: MinecraftConnection, cause: Throwable?) {
        logger.error(
            "Failed to send StartConfiguration to {}: {}",
            player.username,
            cause?.message ?: cause,
        )
        connection.close(true)
    }

    // ---- 延迟 brand 处理 ----

    protected fun captureDeferredBrand(packet: PluginMessagePacket) {
        deferredBrandChannel = packet.channel
        deferredBrandMessage = runCatching {
            PluginMessageUtil.readBrandMessage(packet.content())
        }.getOrNull()
    }

    private fun flushDeferredBrand() {
        val brandChannel = deferredBrandChannel ?: return
        val brandMessage = deferredBrandMessage ?: return
        val brandBuf = Unpooled.buffer()
        ProtocolUtils.writeString(brandBuf, brandMessage)
        queue.sendPacket(
            requiredPhase = OutPreBackendBridge.Phase.CONFIG,
            packet = PluginMessagePacket(brandChannel, brandBuf),
        )
        deferredBrandChannel = null
        deferredBrandMessage = null
    }

    fun onBackendFinishUpdate() {
        flushDeferredBrand()
    }
}

// ---- MinecraftSessionHandler override 子类 ----

class OutPreClientBridgeSessionHandler(
    player: ConnectedPlayer,
    bridge: OutPreBackendBridge,
    configMode: Boolean,
) : OutPreClientBridgeSessionHandlerLogic(player, bridge, configMode),
    MinecraftSessionHandler {

    override fun handle(packet: PluginMessagePacket): Boolean {
        if (configMode && PluginMessageUtil.isMcBrand(packet)) {
            captureDeferredBrand(packet)
            return true
        }
        queue.sendRetained(
            requiredPhase = activeClientPhase(),
            writeNow = { it.write(packet.retain()) },
            retainForQueue = { packet.retain() },
            writer = { connection, queuedPacket -> connection.write(queuedPacket as PluginMessagePacket) },
        )
        return true
    }

    override fun handle(packet: KeepAlivePacket): Boolean {
        queue.send(activeClientPhase()) { it.write(packet) }
        return true
    }

    override fun handle(packet: ClientSettingsPacket): Boolean {
        player.setClientSettings(packet)
        queue.send(activeClientPhase()) { it.write(packet) }
        return true
    }

    override fun handle(packet: ResourcePackResponsePacket): Boolean {
        queue.send(activeClientPhase()) { it.write(packet) }
        return true
    }

    override fun handle(packet: KnownPacksPacket): Boolean {
        queue.send(activeClientPhase()) { it.write(packet) }
        return true
    }

    override fun handle(packet: ServerboundCookieResponsePacket): Boolean {
        queue.send(activeClientPhase()) { it.write(packet) }
        return true
    }

    override fun handle(packet: ServerboundCustomClickActionPacket): Boolean {
        queue.sendRetained(
            requiredPhase = activeClientPhase(),
            writeNow = { it.write(packet.retain()) },
            retainForQueue = { packet.retain() },
            writer = { connection, queuedPacket -> connection.write(queuedPacket as ServerboundCustomClickActionPacket) },
        )
        return true
    }

    override fun handle(packet: CodeOfConductAcceptPacket): Boolean {
        queue.send(activeClientPhase()) { it.write(packet) }
        return true
    }

    override fun handle(packet: PingIdentifyPacket): Boolean {
        queue.send(activeClientPhase()) { it.write(packet) }
        return true
    }

    override fun handle(packet: KeyedPlayerChatPacket): Boolean {
        return handleWaitingAreaInput(packet.message)
    }

    override fun handle(packet: SessionPlayerChatPacket): Boolean {
        return handleWaitingAreaInput(packet.message)
    }

    override fun handle(packet: KeyedPlayerCommandPacket): Boolean {
        return handleWaitingAreaInput("/${packet.command}")
    }

    override fun handle(packet: SessionPlayerCommandPacket): Boolean {
        return handleWaitingAreaInput("/${packet.command}")
    }

    override fun handle(packet: PlayerChatCompletionPacket): Boolean {
        queue.send(OutPreBackendBridge.Phase.PLAY_READY) { it.write(packet) }
        return true
    }

    override fun handle(packet: ChatAcknowledgementPacket): Boolean {
        queue.send(OutPreBackendBridge.Phase.PLAY_READY) { it.write(packet) }
        return true
    }

    override fun handle(packet: LoginPluginResponsePacket): Boolean {
        queue.sendPacket(OutPreBackendBridge.Phase.LOGIN, packet)
        return true
    }

    override fun handle(packet: FinishedUpdatePacket): Boolean {
        val releaseCallback = releaseToVelocityCallback
        if (shouldConsumeFinishedUpdateForVelocityRelease(
                releaseInProgress = releaseCallback != null && releaseToVelocityInProgress,
                configMode = configMode,
                bridgeAwaitingClientConfigurationAck = bridge.isAwaitingClientConfigurationAck(),
            )
        ) {
            releaseToVelocityCallback = null
            releaseCallback?.invoke()
            return true
        }

        if (configMode) {
            bridge.completeConfigurationFromClientAck()
            configMode = false
            player.connection.setActiveSessionHandler(StateRegistry.PLAY, this)
            if (!releaseToVelocityInProgress) {
                maybeSendWaitingAreaCommands(force = true)
            }
            if (releaseToVelocityInProgress && releaseToVelocityCallback != null) {
                sendStartUpdateAndArmConfigSwitch()
            }
            return true
        }
        queue.send(activeClientPhase()) { it.write(packet) }
        return true
    }

    override fun handleGeneric(packet: MinecraftPacket) {
        when (packet) {
            is LegacyChatPacket -> {
                handleWaitingAreaInput(packet.message)
                return
            }

            is UnsignedPlayerCommandPacket -> {
                handleWaitingAreaInput("/${packet.command}")
                return
            }
        }
        queue.sendPacket(activeClientPhase(), packet)
    }

    override fun handleUnknown(buf: ByteBuf) {
        queue.sendRetained(
            requiredPhase = activeClientPhase(),
            writeNow = { it.write(buf.retain()) },
            retainForQueue = { buf.retain() },
            writer = { connection, queuedBuffer -> connection.write(queuedBuffer as ByteBuf) },
        )
    }

    override fun disconnected() {
        queue.clear()
        releaseToVelocityCallback = null
        releaseToVelocityInProgress = false
        releaseRequested = false
        bridge.disconnect()
        runCatching {
            player.reflectedTeardown()
        }
    }
}

internal fun shouldConsumeFinishedUpdateForVelocityRelease(
    releaseInProgress: Boolean,
    configMode: Boolean,
    bridgeAwaitingClientConfigurationAck: Boolean,
): Boolean {
    return releaseInProgress && (!configMode || !bridgeAwaitingClientConfigurationAck)
}

internal fun shouldReleaseDirectlyToVelocityConfig(
    configMode: Boolean,
    bridgeAwaitingClientConfigurationAck: Boolean,
): Boolean {
    return configMode && !bridgeAwaitingClientConfigurationAck
}
