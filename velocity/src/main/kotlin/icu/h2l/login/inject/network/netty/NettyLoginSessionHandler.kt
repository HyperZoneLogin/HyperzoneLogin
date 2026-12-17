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

package icu.h2l.login.inject.network.netty

import com.google.common.primitives.Longs
import com.velocitypowered.api.event.connection.PreLoginEvent
import com.velocitypowered.api.network.ProtocolVersion
import com.velocitypowered.api.proxy.crypto.IdentifiedKey
import com.velocitypowered.api.util.GameProfile
import com.velocitypowered.proxy.VelocityServer
import com.velocitypowered.proxy.connection.MinecraftConnection
import com.velocitypowered.proxy.connection.MinecraftSessionHandler
import com.velocitypowered.proxy.connection.client.InitialLoginSessionHandler
import com.velocitypowered.proxy.connection.client.LoginInboundConnection
import com.velocitypowered.proxy.crypto.EncryptionUtils
import com.velocitypowered.proxy.crypto.SessionKeyExchange
import com.velocitypowered.proxy.protocol.StateRegistry
import com.velocitypowered.proxy.protocol.netty.MinecraftDecoder
import com.velocitypowered.proxy.protocol.packet.ClientboundApplyOptionsPacket
import com.velocitypowered.proxy.protocol.packet.ConnectionOptions
import com.velocitypowered.proxy.protocol.packet.EncryptionRequestPacket
import com.velocitypowered.proxy.protocol.packet.EncryptionResponsePacket
import com.velocitypowered.proxy.protocol.packet.ServerLoginPacket
import com.velocitypowered.proxy.protocol.packet.ServerboundOptionsAppliedPacket
import icu.h2l.api.event.connection.OpenPreLoginEvent
import icu.h2l.api.event.connection.OpenStartAuthEvent
import icu.h2l.api.util.RemapUtils
import icu.h2l.login.HyperZoneLoginMain
import icu.h2l.login.inject.network.NettyReflectionHelper
import icu.h2l.login.inject.network.NettyReflectionHelper.fireLogin
import icu.h2l.login.reflect.VelocityInternalAccess
import icu.h2l.login.util.debugOutPreTrace
import icu.h2l.login.vServer.outpre.handler.OutPreAuthSessionHandler
import icu.h2l.login.vServer.outpre.OutPreVServerAuth
import io.netty.channel.Channel
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import net.kyori.adventure.text.Component
import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.Logger
import org.checkerframework.checker.nullness.qual.MonotonicNonNull
import java.net.InetSocketAddress
import java.security.GeneralSecurityException
import java.security.KeyPair
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.*
import java.util.concurrent.ThreadLocalRandom

/**
 * 拦截并接管客户端登录阶段（等价于改写 Velocity `InitialLoginSessionHandler`）。
 *
 * @HZL-COMPAT[26.4]
 * 升级 Minecraft / Velocity 时必须核对：
 * - `EncryptionRequest` / `EncryptionResponse` 的字段与加密算法（26.4 起为 X25519 + HKDF）；
 * - 是否需要在启用加密前等待 `ApplyOptions` / `OptionsApplied`；
 * - `ServerLoginSuccess` 新增字段（26.2 sessionId、26.4 options）；
 * - 压缩启用的时机（26.4 起延迟到 `LoginAcknowledged`）。
 * 不要直接把新版本 Velocity 的 `InitialLoginSessionHandler` 逻辑照搬到这里而不比对差异。
 */
class NettyLoginSessionHandler(
    private val proxy: VelocityServer,
    private val mcConnection: MinecraftConnection,
    private val channel: Channel,
) : ChannelInboundHandlerAdapter() {
    companion object {
        val logger: Logger = LogManager.getLogger(InitialLoginSessionHandler::class.java)

        /**
         * 26.4+ 密钥交换包里 serverId 字段的固定值，同时也是 HKDF 派生时服务端侧的名字。
         * 与 Velocity `InitialLoginSessionHandler.KEY_EXCHANGE_SERVER_ID` 保持一致。
         */
        private const val KEY_EXCHANGE_SERVER_ID = "server"
    }

    private lateinit var sessionHandler: InitialLoginSessionHandler
    private lateinit var inbound: LoginInboundConnection
    private var forceKeyAuthentication: Boolean = false
    private lateinit var login: @MonotonicNonNull ServerLoginPacket
    private var verify: ByteArray = VelocityInternalAccess.EMPTY_BYTE_ARRAY
    private var onlineMode: Boolean = true

    // ==== Minecraft 26.4+ 登录密钥交换（X25519 + HKDF，延迟启用加密） ====
    // 26.4 起登录加密从 RSA 改为 X25519，并且客户端要在 ApplyOptions 确认后才切换加密；
    // 这里的字段保存请求与确认窗口之间的中间态，不能在未收到确认前启用加密。
    private var keyExchangePair: KeyPair? = null
    private var keyExchangeSalt: Long = 0L
    private var keyExchangeShouldAuthenticate: Boolean = false
    private var pendingSessionKeys: SessionKeyExchange.SessionKeys? = null
    private var pendingServerId: String? = null


    override fun channelRead(ctx: ChannelHandlerContext, msg: Any?) {
        initFields()

        when (msg) {
            is ServerLoginPacket -> handleServerLogin(ctx, msg)
            is EncryptionResponsePacket -> handleEncryptionResponse(ctx, msg)
            is ServerboundOptionsAppliedPacket -> handleOptionsApplied(ctx, msg)
            else -> super.channelRead(ctx, msg)
        }
    }

    private fun initFields() {
        if (::sessionHandler.isInitialized) {
            return
        }

        val sessionHandler = mcConnection.activeSessionHandler as? InitialLoginSessionHandler ?: return
        this.sessionHandler = sessionHandler

        this.inbound = VelocityInternalAccess.getInitialLoginSessionHandlerInbound(sessionHandler)

        forceKeyAuthentication = VelocityInternalAccess.velocityPropertiesReadBoolean(
            "auth.forceSecureProfiles",
            proxy.configuration.isForceKeyAuthentication
        )
    }

    private fun retire() {
        channel.pipeline().remove(this)
    }

    private fun generateEncryptionRequest(shouldAuthenticate: Boolean): EncryptionRequestPacket {
        // ==== 26.4+ 版本兼容：登录加密请求格式变更 ====
        // 26.4 起不再使用 RSA + verifyToken，而是 X25519 公钥 + salt 的密钥交换；
        // 字段依次为 salt(long)、serverId("server")、publicKey(X.509)、shouldAuthenticate。
        // 对应的响应处理见 [handleEncryptionResponse] / [handleOptionsApplied]。
        if (mcConnection.protocolVersion.noLessThan(ProtocolVersion.MINECRAFT_26_4)) {
            val secureRandom = SecureRandom()
            val keyPair = SessionKeyExchange.generateKeyPair(secureRandom)
            keyExchangePair = keyPair
            keyExchangeSalt = secureRandom.nextLong()
            keyExchangeShouldAuthenticate = shouldAuthenticate

            val request = EncryptionRequestPacket()
            request.serverId = KEY_EXCHANGE_SERVER_ID
            request.publicKey = keyPair.public.encoded
            request.salt = keyExchangeSalt
            VelocityInternalAccess.setEncryptionRequestShouldAuthenticate(request, shouldAuthenticate)
            return request
        }

        val verify = ByteArray(4)
        ThreadLocalRandom.current().nextBytes(verify)

        val request = EncryptionRequestPacket()
        request.publicKey = proxy.serverKeyPair.public.encoded
        request.verifyToken = verify
        VelocityInternalAccess.setEncryptionRequestShouldAuthenticate(request, shouldAuthenticate)
        return request
    }


    //    0-LOGIN_PACKET_EXPECTED 1-LOGIN_PACKET_RECEIVED 2-ENCRYPTION_REQUEST_SENT 3-ENCRYPTION_RESPONSE_RECEIVED
//    4-START 5-SUCCESS_SENT 6-ACKNOWLEDGED
    private var cState = 0
    private fun aState(expectedState: Int) {
        if (this.cState != expectedState) {
            if (MinecraftDecoder.DEBUG) {
                logger.error(
                    "{} Received an unexpected packet requiring state {}, but we are in {}",
                    inbound,
                    expectedState, this.cState
                )
            }
            mcConnection.close(true)
        }
    }

    private val server get() = proxy

    private fun handleServerLogin(ctx: ChannelHandlerContext, packet: ServerLoginPacket) {
        aState(0)
        cState = 1
        debugOutPreTrace {
            "netty.handleServerLogin channel=${mcConnection.channel} username=${packet.username} holderUuid=${packet.holderUuid} protocol=${mcConnection.protocolVersion} sessionHandler=${mcConnection.activeSessionHandler?.javaClass?.name ?: "null"}"
        }
        val playerKey: IdentifiedKey? = packet.playerKey
        if (playerKey != null) {
            if (playerKey.hasExpired()) {
                inbound.disconnect(Component.translatable("multiplayer.disconnect.invalid_public_key_signature"))
                return
            }
            val isKeyValid: Boolean =
                if (playerKey.keyRevision == IdentifiedKey.Revision.LINKED_V2
                    && VelocityInternalAccess.isIdentifiedKeyImpl(playerKey)
                ) {
                    VelocityInternalAccess.identifiedKeyImplInternalAddHolder(playerKey, packet.holderUuid)
                } else {
                    playerKey.isSignatureValid
                }

            if (!isKeyValid) {
                inbound.disconnect(Component.translatable("multiplayer.disconnect.invalid_public_key"))
            }
        } else if (mcConnection.protocolVersion.noLessThan(ProtocolVersion.MINECRAFT_1_19)
            && forceKeyAuthentication
            && mcConnection.protocolVersion.lessThan(ProtocolVersion.MINECRAFT_1_19_3)
        ) {
            inbound.disconnect(Component.translatable("multiplayer.disconnect.missing_public_key"))
        }
        inbound.setPlayerKey(playerKey)
        this.login = packet

        val event = PreLoginEvent(inbound, login.getUsername(), login.holderUuid)
        proxy.eventManager.fire(event).thenRunAsync({
            if (mcConnection.isClosed) {
                // The player was disconnected
                return@thenRunAsync
            }
            val result = event.result
            val disconnectReason = result.reasonComponent
            if (disconnectReason.isPresent) {
                // The component is guaranteed to be provided if the connection was denied.
                inbound.disconnect(disconnectReason.get())
                return@thenRunAsync
            }

            inbound.fireLogin {
                if (mcConnection.isClosed) {
                    // The player was disconnected
                    return@fireLogin
                }
                mcConnection.eventLoop().execute {

                    val holderUuid: UUID? = login.holderUuid
                    val userName: String = login.getUsername()
                    val host = if (inbound.rawVirtualHost.isPresent) inbound.rawVirtualHost.get() else ""
                    val remoteAddress = mcConnection.remoteAddress as InetSocketAddress
                    val playerIp = remoteAddress.hostString

                    val openPreLoginEvent =
                        OpenPreLoginEvent(holderUuid, userName, host, playerIp, mcConnection.channel)
                    proxy.eventManager.fire(openPreLoginEvent).thenRunAsync({
                        val resolvedOnlineMode = openPreLoginEvent.isOnline
                            && !result.isForceOfflineMode
                        debugOutPreTrace {
                            "netty.handleServerLogin after-OpenPreLogin channel=${mcConnection.channel} username=$userName allow=${openPreLoginEvent.allow} requestedOnline=${openPreLoginEvent.isOnline} resolvedOnline=$resolvedOnlineMode forceOffline=${result.isForceOfflineMode} onlineAllowed=${result.isOnlineModeAllowed} host=$host playerIp=$playerIp"
                        }
                        if (!openPreLoginEvent.allow) {
                            inbound.disconnect(openPreLoginEvent.disconnectMessage)
                            return@thenRunAsync
                        }
                        onlineMode = resolvedOnlineMode
                        if (mcConnection.protocolVersion.noLessThan(ProtocolVersion.MINECRAFT_1_20_5)) {
//                            高版本离线也可以加密
                            val request: EncryptionRequestPacket = generateEncryptionRequest(onlineMode)
                            // 26.4+ 的请求里没有 verifyToken，密钥确认走签名校验
                            if (mcConnection.protocolVersion.lessThan(ProtocolVersion.MINECRAFT_26_4)) {
                                this.verify = request.verifyToken.copyOf(4)
                            }
                            mcConnection.write(request)
                            cState = 2
                        } else {
//                            太低的版本不能发加密包，不然会退出
                            if (onlineMode) {
                                //低版本不用管shoudAuthenticate，没有这个参数
                                val request: EncryptionRequestPacket = generateEncryptionRequest(true)
                                this.verify = request.verifyToken.copyOf(4)
                                mcConnection.write(request)
                                cState = 2

//                            this.currentState = InitialLoginSessionHandler.LoginState.ENCRYPTION_REQUEST_SENT;
                            } else {
                                doLogin(encrypt = false, serverId = "", decryptedSharedSecret = null)
                            }
                        }

                    }, mcConnection.eventLoop()).exceptionally { ex: Throwable? ->
                        logger.error("Exception in pre-login stage", ex)
                        null
                    }
                }
            }
        }, mcConnection.eventLoop()).exceptionally { ex: Throwable? ->
            logger.error("Exception in pre-login stage", ex)
            null
        }
    }

    private fun doLogin(encrypt: Boolean, serverId: String?, decryptedSharedSecret: ByteArray?) {

        val remoteAddress = mcConnection.remoteAddress as InetSocketAddress
        val playerIp = remoteAddress.hostString
        
        val actualUuid = login.holderUuid ?: run {
            val prefix = HyperZoneLoginMain.getCoreConfig().remap.prefix
            RemapUtils.genUUID(login.getUsername(), prefix)
        }
        
        val openStartAuthEvent = OpenStartAuthEvent(
            login.getUsername(),
            actualUuid,
            serverId!!,
            playerIp,
            mcConnection.channel,
            onlineMode
        )
        val preProfile = GameProfile(actualUuid, login.username, Collections.emptyList())

        openStartAuthEvent.gameProfile = preProfile

        proxy.eventManager.fire(openStartAuthEvent).thenRunAsync(
            {
                debugOutPreTrace {
                    "netty.doLogin after-OpenStartAuth channel=${mcConnection.channel} username=${login.username} allow=${openStartAuthEvent.allow} onlineMode=$onlineMode gameProfile=${openStartAuthEvent.gameProfile} encrypt=$encrypt"
                }
                if (mcConnection.isClosed) {
                    // The player disconnected after we authenticated them.
                    return@thenRunAsync
                }
                // Go ahead and enable encryption. Once the client sends EncryptionResponse, encryption
                // is enabled.
                try {
                    if (encrypt) {
//                            logger.info(
//                                    "已开启加密为 {} ({})",
//                                    login.getUsername(), playerIp);
                        mcConnection.enableEncryption(decryptedSharedSecret)
                    }
                } catch (e: GeneralSecurityException) {
                    logger.error("Unable to enable encryption for connection", e)
                    // At this point, the connection is encrypted, but something's wrong on our side and
                    // we can't do anything about it.
                    mcConnection.close(true)
                    return@thenRunAsync
                }

                val getUser = openStartAuthEvent.gameProfile

                if (!openStartAuthEvent.allow) {
                    inbound.disconnect(openStartAuthEvent.disconnectMessage)
                    return@thenRunAsync
                }

                val authSessionHandler =
                    createHandler(
                        proxy, inbound, getUser, onlineMode = onlineMode,
                        UUID.randomUUID().toString() // For LoginEvent, not important
                    )

                debugOutPreTrace {
                    "netty.doLogin selected-handler channel=${mcConnection.channel} username=${login.username} handler=${authSessionHandler.javaClass.name} gameProfile=$getUser"
                }

                mcConnection.setActiveSessionHandler(StateRegistry.LOGIN, authSessionHandler)

                retire()
            }, mcConnection.eventLoop()
        ).exceptionally { ex: Throwable? ->
            logger.error("Exception in login stage", ex)
            null
        }
    }

    private fun handleEncryptionResponse(ctx: ChannelHandlerContext, packet: EncryptionResponsePacket) {
        aState(2)
        cState = 3
        check(this::login.isInitialized) { "No ServerLogin packet received yet." }

        // ==== 26.4+ 版本兼容：X25519 密钥交换响应 ====
        // 不能在这里立刻 enableEncryption：客户端要等收到 ApplyOptions 并确认后才切加密。
        if (mcConnection.protocolVersion.noLessThan(ProtocolVersion.MINECRAFT_26_4)) {
            handleKeyExchangeResponse(packet)
            return
        }

        check(verify.isNotEmpty()) { "No EncryptionRequest packet sent yet." }

        try {
            val serverKeyPair: KeyPair = server.serverKeyPair
            if (inbound.identifiedKey != null) {
                val playerKey = inbound.identifiedKey
                check(
                    playerKey!!.verifyDataSignature(
                        packet.verifyToken, verify,
                        Longs.toByteArray(packet.getSalt())
                    )
                ) { "Invalid client public signature." }
            } else {
                val decryptedVerifyToken = EncryptionUtils.decryptRsa(serverKeyPair, packet.verifyToken)
                check(
                    MessageDigest.isEqual(
                        verify,
                        decryptedVerifyToken
                    )
                ) { "Unable to successfully decrypt the verification token." }
            }

            val decryptedSharedSecret = EncryptionUtils.decryptRsa(serverKeyPair, packet.sharedSecret)
            val serverId = EncryptionUtils.generateServerId(decryptedSharedSecret, serverKeyPair.public)

            doLogin(encrypt = true, serverId = serverId, decryptedSharedSecret = decryptedSharedSecret)
        } catch (e: Throwable) {
            logger.error("认证出错", e)
            mcConnection.close(true)
        }
    }

    // ==== MC 26.4+ 版本兼容：X25519 密钥交换（替代 RSA EncryptionResponse 校验） ====
    private fun handleKeyExchangeResponse(packet: EncryptionResponsePacket) {
        val keyPair = keyExchangePair ?: throw IllegalStateException("No EncryptionRequest packet sent yet.")
        keyExchangePair = null
        try {
            val keys = SessionKeyExchange.deriveServerSide(
                keyPair,
                KEY_EXCHANGE_SERVER_ID,
                SessionKeyExchange.parsePublicKey(packet.publicKey),
                login.getUsername(),
                mcConnection.protocolVersion.protocol,
                keyExchangeSalt,
                keyExchangeShouldAuthenticate,
            )
            check(MessageDigest.isEqual(keys.integrityDigest(), packet.signature)) {
                "Invalid key exchange signature."
            }
            pendingSessionKeys = keys
            pendingServerId = keys.serverId()

            // 26.4+：先让客户端切换加密，等它回复 ServerboundOptionsAppliedPacket 后才能
            // 启用本端加密并继续登录流程（否则会解析到明文/密文混合的数据）。
            mcConnection.write(ClientboundApplyOptionsPacket(ConnectionOptions.ENCRYPTION))
            cState = 4
        } catch (e: Throwable) {
            logger.error("26.4 密钥交换认证出错", e)
            mcConnection.close(true)
        }
    }

    // ==== MC 26.4+ 版本兼容：客户端确认 ApplyOptions 后才真正启用加密 ====
    private fun handleOptionsApplied(ctx: ChannelHandlerContext, packet: ServerboundOptionsAppliedPacket) {
        if (mcConnection.protocolVersion.lessThan(ProtocolVersion.MINECRAFT_26_4)) {
            super.channelRead(ctx, packet)
            return
        }
        aState(4)
        cState = 5

        val keys = pendingSessionKeys
        val serverId = pendingServerId
        pendingSessionKeys = null
        pendingServerId = null
        if (keys == null || serverId == null) {
            mcConnection.close(true)
            return
        }

        try {
            mcConnection.enableEncryption(keys)
        } catch (e: GeneralSecurityException) {
            logger.error("Unable to enable encryption for connection", e)
            mcConnection.close(true)
            return
        }

        doLogin(encrypt = false, serverId = serverId, decryptedSharedSecret = null)
    }


    private fun createHandler(
        server: VelocityServer?,
        inbound: LoginInboundConnection?,
        profile: GameProfile?,
        onlineMode: Boolean,
        serverIdHash: String,
    ): MinecraftSessionHandler {
        val activeAdapter = HyperZoneLoginMain.getInstance().serverAdapter
        if (activeAdapter is OutPreVServerAuth) {
//            OutPre则使用我们的
            return OutPreAuthSessionHandler(
                server = requireNotNull(server),
                inbound = requireNotNull(inbound),
                initialProfile = requireNotNull(profile),
                onlineMode = onlineMode,
                serverIdHash = serverIdHash,
                outPre = activeAdapter,
            )
        }else{
            return NettyReflectionHelper.createAuthSessionHandler(
                server,
                inbound,
                profile,
                onlineMode,
                serverIdHash,
            )
        }
    }

}