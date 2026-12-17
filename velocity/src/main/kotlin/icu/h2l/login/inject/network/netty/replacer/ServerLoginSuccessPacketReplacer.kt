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

package icu.h2l.login.inject.network.netty.replacer

import com.velocitypowered.proxy.protocol.packet.ServerLoginSuccessPacket
import icu.h2l.api.event.profile.ServerLoginSuccessEvent
import icu.h2l.api.player.ClientLoginIdentity
import icu.h2l.api.log.error
import icu.h2l.login.HyperZoneLoginMain
import icu.h2l.login.manager.HyperZonePlayerManager
import icu.h2l.login.util.debugNetworkRewrite
import io.netty.channel.Channel
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelOutboundHandlerAdapter
import io.netty.channel.ChannelPromise

/**
 * 登录成功包身份改写器。
 *
 * @HZL-COMPAT[26.4]
 * 只 rewrites uuid/username/properties，必须保留 `ServerLoginSuccessPacket` 的新增字段
 * （26.2 sessionId、26.4 options）。升级协议后确认这些字段没有被替换/重建包时丢失。
 */
class ServerLoginSuccessPacketReplacer(
    private val channel: Channel
) : ChannelOutboundHandlerAdapter() {

    override fun write(ctx: ChannelHandlerContext, msg: Any?, promise: ChannelPromise?) {
        try {
            if (msg !is ServerLoginSuccessPacket) {
                super.write(ctx, msg, promise)
                return
            }

            val hyperPlayer = runCatching {
                HyperZonePlayerManager.getByChannelOrNull(channel)
            }.getOrNull()

            if (hyperPlayer == null) {
                debugNetworkRewrite {
                    "[ProfileSkinFlow] login success passthrough: no hyper player for channel=$channel"
                }
                super.write(ctx, msg, promise)
                return
            }

            val event = ServerLoginSuccessEvent(
                hyperZonePlayer = hyperPlayer,
                currentUuid = msg.uuid,
                currentUsername = msg.username,
                currentProperties = msg.properties
            )
            HyperZoneLoginMain.getInstance().proxy.eventManager.fire(event).join()

            if (event.rewritePacket) {
                msg.uuid = event.uuid
                msg.username = event.username
                msg.properties = event.properties
            }

            // 记录客户端最终实际收到的登录身份（包含事件监听器对 uuid/name 的改写）。
            // 这是跨流程唯一的“登录成功包身份事实”：
            // 阻塞流程通常是 IGP，等待区桥接流程通常是 loginIdentity；
            // 后续 self skin replay / tab ADD_PLAYER 必须复用该值，不能重新猜。
            hyperPlayer.markLoginSuccessIdentity(
                ClientLoginIdentity(
                    name = msg.username,
                    uuid = msg.uuid,
                )
            )

            // 联动：客户端已进入 PLAY，chat session 窗口打开。
            // 需要感知该窗口的子模块（如 helper-chatsession）据此收紧兜底退役预算。
            hyperPlayer.markLoginSuccessSent()

            ctx.pipeline().remove(this)
            super.write(ctx, msg, promise)
        } catch (throwable: Throwable) {
            error(throwable) { "ServerLoginSuccessPacketReplacer write failed: ${throwable.message}" }
            try {
                ctx.fireExceptionCaught(throwable)
            } catch (_: Throwable) {
                // ignore
            }
        }
    }


}
