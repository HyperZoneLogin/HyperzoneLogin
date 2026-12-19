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
 * 官方 Velocity 版本的配置切换兼容 Provider。
 *
 * @HZL-COMPAT[26.4]
 * 升级官方 Velocity 时核对 `MinecraftConnection#addPlayPacketQueueOutboundHandler` 签名与语义。
 */
internal object VelocityConfigSwitchCompatibilityProvider {
    val current: VelocityConfigSwitchCompatibility = OfficialVelocityConfigSwitchCompatibility
}

private object OfficialVelocityConfigSwitchCompatibility : VelocityConfigSwitchCompatibility {
    override fun installConfigurationSwitchQueueHandlers(connection: MinecraftConnection) {
        connection.addPlayPacketQueueOutboundHandler()
    }
}
