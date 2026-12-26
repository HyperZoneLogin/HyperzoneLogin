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

package icu.h2l.api.event.config

import icu.h2l.api.config.HZLConfig

/**
 * 插件配置（[HZLConfig]）的生命周期事件。
 */
interface HZLConfigEvent {
    val config: HZLConfig<*>
}

/**
 * 插件配置已加载（[HZLConfig.reload] / [HZLConfig.set] / [HZLConfig.update]）。
 *
 * 监听器只应读取 [config]；批量重载时，其它配置可能尚未重载。
 */
data class HZLConfigLoadedEvent(
    override val config: HZLConfig<*>,
) : HZLConfigEvent

/**
 * 插件配置文件已更新（[HZLConfig.update]）。
 */
data class HZLConfigUpdatedEvent(
    override val config: HZLConfig<*>,
) : HZLConfigEvent
