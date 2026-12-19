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

package icu.h2l.login.compat

import com.velocitypowered.proxy.connection.MinecraftConnection

/**
 * 官方 Velocity 与 Velocity-CTD 在 PLAY -> CONFIG 重配置切换上的兼容差异入口。
 *
 * @HZL-COMPAT[26.4]
 * 升级任意一方时核对该能力仍存在：
 * - 官方 Velocity：`MinecraftConnection#addPlayPacketQueueOutboundHandler`
 * - Velocity-CTD：`MinecraftConnection#addReconfigurationPlayPacketQueueHandler`
 *   （除出站缓存外，还会丢弃切换窗口内的旧状态入站包）
 */
internal interface VelocityConfigSwitchCompatibility {
    /**
     * 在已经写出 StartUpdatePacket 并切换出站编码器后，安装配置切换窗口所需的包队列处理器。
     *
     * 必须在客户端连接的事件循环上调用。
     */
    fun installConfigurationSwitchQueueHandlers(connection: MinecraftConnection)
}
