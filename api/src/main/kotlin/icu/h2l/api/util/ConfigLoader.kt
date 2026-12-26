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

package icu.h2l.api.util

import icu.h2l.api.log.warn
import io.leangen.geantyref.GenericTypeReflector
import io.leangen.geantyref.TypeToken
import org.spongepowered.configurate.BasicConfigurationNode
import org.spongepowered.configurate.CommentedConfigurationNode
import org.spongepowered.configurate.ConfigurationNode
import org.spongepowered.configurate.ConfigurationOptions
import org.spongepowered.configurate.hocon.HoconConfigurationLoader
import org.spongepowered.configurate.kotlin.objectMapperFactory
import org.spongepowered.configurate.loader.ParsingException
import org.spongepowered.configurate.objectmapping.ConfigSerializable
import org.spongepowered.configurate.serialize.CoercionFailedException
import org.spongepowered.configurate.serialize.TypeSerializer
import org.spongepowered.configurate.serialize.TypeSerializerCollection
import java.lang.reflect.Type
import java.nio.file.Files
import java.nio.file.Path

object ConfigLoader {
    inline fun <reified T : Any> loadConfig(
        dataDirectory: Path,
        fileName: String,
        noinline defaultProvider: () -> T,
    ): T = loadConfig(dataDirectory.resolve(fileName), T::class.java, defaultProvider)

    @PublishedApi
    internal fun <T : Any> loadConfig(path: Path, type: Class<T>, defaultProvider: () -> T): T {
        if (Files.notExists(path)) {
            return defaultProvider().also { saveConfig(path, it) }
        }
        return try {
            val node = buildLoader(path).load()
            warnSchemaMismatch(path, node, type, defaultProvider)
            node.get(type) ?: defaultProvider()
        } catch (e: Exception) {
            throw IllegalStateException("加载配置文件 ${path.fileName} 失败：${errorMessage(e)}", e)
        }
    }

    internal fun errorMessage(e: Exception): String? =
        (e as? ParsingException)?.cause?.message ?: e.message

    fun saveConfig(path: Path, config: Any) {
        val loader = buildLoader(path)
        saveNode(loader, loader.load().set(config))
    }

    internal fun saveNode(loader: HoconConfigurationLoader, node: CommentedConfigurationNode) {
        ConfigCommentTranslatorProvider.getOrNull()?.let { translateNodeComments(node, it) }
        loader.save(node)
    }

    internal fun buildLoader(path: Path): HoconConfigurationLoader =
        HoconConfigurationLoader.builder()
            .defaultOptions { opts ->
                opts.shouldCopyDefaults(false).serializers {
                    it.register(mapType, SectionSerializer(TypeSerializerCollection.defaults().get(mapType)!!))
                    it.register(::isSection, SectionSerializer(objectMapperFactory().asTypeSerializer()))
                }
            }
            .path(path)
            .build()

    private val mapType = object : TypeToken<Map<*, *>>() {}

    private fun isSection(type: Type): Boolean =
        GenericTypeReflector.erase(type).isAnnotationPresent(ConfigSerializable::class.java)

    internal fun <T : Any> warnSchemaMismatch(
        path: Path,
        node: ConfigurationNode,
        type: Class<T>,
        defaultProvider: () -> T,
    ) {
        runCatching {
            val expected = buildLoader(path).createNode().set(type, defaultProvider())
            val missing = mutableListOf<String>()
            val extra = mutableListOf<String>()
            collectSchemaMismatch(expected, node, collectWholeValuePaths(type), missing, extra)

            if (missing.isNotEmpty() || extra.isNotEmpty()) {
                warn {
                    buildString {
                        append("[ConfigLoader] 检测到 \"${path.fileName}\" 与当前版本 schema 不一致")
                        append("。请运行 /hzl config update 一键修复")
                        append("（保留旧值、删除多余项、补齐缺失默认值）。")
                        if (extra.isNotEmpty()) append(" 多余键: $extra.")
                        if (missing.isNotEmpty()) append(" 缺失键: $missing.")
                    }
                }
            }
        }
    }

    private fun translateNodeComments(node: CommentedConfigurationNode, translator: ConfigCommentTranslator) {
        node.comment()?.let { translator.translate(it.trim()) }?.let { node.comment(it) }
        node.childrenMap().values.forEach { translateNodeComments(it, translator) }
        node.childrenList().forEach { translateNodeComments(it, translator) }
    }

    private fun collectSchemaMismatch(
        expected: ConfigurationNode,
        actual: ConfigurationNode,
        wholeValues: Set<List<String>>,
        missing: MutableList<String>,
        extra: MutableList<String>,
    ) {
        if (!expected.isMap || !actual.isMap || keyPathOf(expected) in wholeValues) return

        val expectedChildren = expected.childrenMap()
        val actualChildren = actual.childrenMap()
        (expectedChildren - actualChildren.keys).values.mapTo(missing) { keyPathOf(it).joinToString(".") }
        (actualChildren - expectedChildren.keys).values.mapTo(extra) { keyPathOf(it).joinToString(".") }

        expectedChildren.forEach { (key, child) ->
            actualChildren[key]?.let { collectSchemaMismatch(child, it, wholeValues, missing, extra) }
        }
    }

    internal fun collectWholeValuePaths(type: Type): Set<List<String>> =
        HashSet<List<String>>().also { collectWholeValuePaths(type, BasicConfigurationNode.root(), it, emptySet()) }

    private fun collectWholeValuePaths(
        type: Type,
        node: ConfigurationNode,
        result: MutableSet<List<String>>,
        outerTypes: Set<Type>,
    ) {
        if (type in outerTypes) return
        val mapper = runCatching { objectMapperFactory().get(type) }.getOrNull() ?: return
        mapper.fields().forEach { field ->
            val child = field.resolveNode(node) ?: return@forEach
            val fieldType = field.resolvedType().type
            when {
                Map::class.java.isAssignableFrom(GenericTypeReflector.erase(fieldType)) -> result += keyPathOf(child)
                isSection(fieldType) -> collectWholeValuePaths(fieldType, child, result, outerTypes + type)
            }
        }
    }

    internal fun keyPathOf(node: ConfigurationNode): List<String> = node.path().map { it.toString() }
}

private class SectionSerializer<T : Any>(private val delegate: TypeSerializer<T>) : TypeSerializer<T> {
    override fun deserialize(type: Type, node: ConfigurationNode): T {
        if (!node.isMap && !node.empty()) {
            throw CoercionFailedException(type, node.raw(), "{ … }")
        }
        return delegate.deserialize(type, node)
    }

    override fun serialize(type: Type, obj: T?, node: ConfigurationNode) = delegate.serialize(type, obj, node)

    override fun emptyValue(type: Type, options: ConfigurationOptions): T? = delegate.emptyValue(type, options)
}
