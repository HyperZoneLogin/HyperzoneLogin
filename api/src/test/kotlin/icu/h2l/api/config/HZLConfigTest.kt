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

package icu.h2l.api.config

import com.velocitypowered.api.event.EventManager
import com.velocitypowered.api.proxy.ProxyServer
import icu.h2l.api.HyperZoneApi
import icu.h2l.api.HyperZoneApiProvider
import icu.h2l.api.event.config.HZLConfigEvent
import icu.h2l.api.event.config.HZLConfigLoadedEvent
import icu.h2l.api.event.config.HZLConfigUpdatedEvent
import icu.h2l.api.log.HyperZoneLogApi
import icu.h2l.api.testutil.NoopLogger
import icu.h2l.api.testutil.RecordingLogger
import icu.h2l.api.util.ConfigCommentTranslator
import icu.h2l.api.util.ConfigCommentTranslatorProvider
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.spongepowered.configurate.loader.ParsingException
import org.spongepowered.configurate.objectmapping.ConfigSerializable
import org.spongepowered.configurate.objectmapping.meta.Comment
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class HZLConfigTest {

    @ConfigSerializable
    data class TestConfig(
        @Comment("test.foo")
        val foo: String = "default-foo",
        @Comment("test.bar")
        val bar: Boolean = true,
        @Comment("test.nested")
        val nested: Nested = Nested(),
    ) {
        @ConfigSerializable
        data class Nested(
            @Comment("test.nested.value")
            val value: Int = 42,
        )
    }

    @ConfigSerializable
    class GroupsConfig {
        @Comment("groups.section")
        var section: Section = Section()

        @Comment("groups.groups")
        var groups: MutableMap<String, MutableList<String>> = mutableMapOf("default" to mutableListOf("a", "b"))

        @Comment("groups.labels")
        var labels: MutableMap<String, String> = mutableMapOf("l0" to "default")

        @ConfigSerializable
        class Section(
            @param:Comment("groups.section.a")
            val a: Int = 1,
            @param:Comment("groups.section.b")
            val b: Int = 2,
            @param:Comment("groups.section.tags")
            val tags: Map<Int, String> = mapOf(0 to "default"),
        )
    }

    @ConfigSerializable
    data class RawTypesConfig(
        @Comment("raw.long")
        val long: Long = 7L,
        @Comment("raw.float")
        val float: Float = 1.5f,
        @Comment("raw.map")
        val map: Map<Int, String> = mapOf(1 to "a"),
    )

    @TempDir
    lateinit var tempDir: Path

    private val events: MutableList<HZLConfigEvent> = Collections.synchronizedList(mutableListOf())
    private val logger = RecordingLogger()

    @BeforeEach
    fun setUp() {
        bindApi { events += it }
        HyperZoneLogApi.registerLogger(logger)
    }

    @AfterEach
    fun tearDown() {
        HZLConfigRegistry.unregister("test")
        HZLConfigRegistry.unregister("test-other")
        clearApiProvider()
        ConfigCommentTranslatorProvider.clear()
        HyperZoneLogApi.registerLogger(NoopLogger)
    }

    private fun bindApi(onFire: (HZLConfigEvent) -> Unit) {
        lateinit var api: HyperZoneApi
        api = Proxy.newProxyInstance(
            HyperZoneApi::class.java.classLoader,
            arrayOf(HyperZoneApi::class.java, ProxyServer::class.java, EventManager::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getProxy", "getEventManager" -> api
                "fire" -> CompletableFuture.supplyAsync { args.single().also { onFire(it as HZLConfigEvent) } }
                    .orTimeout(10, TimeUnit.SECONDS)
                else -> error("unexpected ${method.name}")
            }
        } as HyperZoneApi
        HyperZoneApiProvider.bind(api)
    }

    private fun clearApiProvider() {
        HyperZoneApiProvider::class.java.getDeclaredField("api").apply { isAccessible = true }.set(null, null)
    }

    private fun bindTranslator(onTranslate: (String) -> String?) {
        ConfigCommentTranslatorProvider.bind(object : ConfigCommentTranslator {
            override fun translate(key: String): String? = onTranslate(key)
            override fun reload() = Unit
        })
    }

    private fun newConfig(id: String = "test"): HZLConfig<TestConfig> = HZLConfig(id, tempDir) { TestConfig() }

    private fun readConfig(fileName: String = "test.conf"): String =
        Files.readString(tempDir.resolve(fileName), StandardCharsets.UTF_8)

    private fun writeConfig(text: String, fileName: String = "test.conf") {
        Files.writeString(tempDir.resolve(fileName), text, StandardCharsets.UTF_8)
    }

    private inline fun <reified E : Throwable> assertRejected(config: HZLConfig<*>, operation: () -> Unit): E {
        val before = config.get()
        val fileBefore = readConfig()
        events.clear()

        val error = assertThrows<E> { operation() }

        assertSame(before, config.get())
        assertEquals(fileBefore, readConfig())
        assertTrue(events.isEmpty(), "失败时不应派发事件：$events")
        return error
    }

    @Test
    fun `reads values by comment id`() {
        val config = newConfig()
        assertFalse(config.isLoaded())
        assertThrows<IllegalStateException> { config.get() }

        config.reload()

        assertTrue(config.isLoaded())
        assertEquals(TestConfig(), config.get())
        assertEquals("default-foo", config.get("test.foo"))
        assertEquals(true, config.get("test.bar"))
        assertEquals(42, config.get("test.nested.value"))
    }

    @Test
    fun `first creation writes the default file with translated comments`() {
        bindTranslator { key -> if (key == "test.foo") "译文" else null }

        newConfig().reload()

        val text = readConfig()
        assertTrue(text.contains("default-foo") && text.contains("译文"), text)
        assertTrue(text.contains("test.bar"), "没有译文的注释应保留 Comment id：$text")
    }

    @Test
    fun `first creation raw values match a later reload`() {
        val config = HZLConfig("test", tempDir) { RawTypesConfig() }
        val ids = listOf("raw.long", "raw.float", "raw.map")
        config.reload()
        val first = ids.associateWith { config.get(it) }

        config.reload()

        assertEquals(first, ids.associateWith { config.get(it) })
    }

    @Test
    fun `reload reflects external file changes`() {
        val config = newConfig()
        config.reload()

        writeConfig("foo=\"external-foo\"\nnested { value=9 }\n")
        config.reload()

        assertEquals("external-foo", config.get("test.foo"))
        assertEquals(TestConfig(foo = "external-foo", nested = TestConfig.Nested(9)), config.get())
        assertNull(config.get("test.bar"))
    }

    @Test
    fun `set writes value and refreshes cache`() {
        writeConfig("foo=\"only-foo\"\n")
        val config = newConfig()
        config.reload()

        assertTrue(config.contains("test.bar"))
        config.set("test.bar", false)

        assertEquals(false, config.get("test.bar"))
        assertEquals(TestConfig(foo = "only-foo", bar = false), config.get())
        assertFalse(readConfig().contains("nested"), "不应写入其它缺失键：${readConfig()}")
    }

    @Test
    fun `set rejects unknown id, invalid value and invalid file`() {
        val config = newConfig()
        config.reload()

        assertFalse(config.contains("test.unknown"))
        assertNull(config.get("test.unknown"))
        val unknown = assertRejected<IllegalArgumentException>(config) { config.set("test.unknown", "value") }
        assertTrue(unknown.message!!.contains("未知 Comment id 'test.unknown'"), "应指出未知的 id：${unknown.message}")

        val invalid = assertRejected<IllegalArgumentException>(config) { config.set("test.bar", "not-a-boolean") }
        assertTrue(invalid.message!!.contains("test.bar"), "异常应指出出错的配置项：${invalid.message}")

        writeConfig("nested { value = \"not-a-number\" }\n")
        val file = assertRejected<IllegalStateException>(config) { config.set("test.bar", false) }
        assertTrue(file.message!!.contains("配置文件 test.conf 无法解析"), "应指出问题在配置文件：${file.message}")
    }

    @Test
    fun `syntax error is rejected by every operation`() {
        val config = newConfig()
        config.reload()
        writeConfig("bar = {{{\n")

        for (operation in listOf(config::reload, config::update, { config.set("test.bar", false) })) {
            val error = assertRejected<IllegalStateException>(config, operation)
            assertTrue(error.message!!.contains("加载配置文件 test.conf 失败"), "应指出出错的文件：${error.message}")
            val reason = (error.cause as ParsingException).cause!!.message!!
            assertTrue(error.message!!.contains(reason), "应包含解析错误原因：${error.message}")
        }
    }

    @Test
    fun `value of the wrong type in the file is rejected`() {
        val config = HZLConfig("test", tempDir) { GroupsConfig() }
        config.reload()
        val invalid = mapOf(
            "section { a = not-a-number }" to "[section, a]",
            "section = 5" to "[section]",
            "groups = [a, b]" to "[groups]",
        )

        for ((text, key) in invalid) {
            writeConfig("# 用户注释\nobsolete = 1\n$text\n")
            val error = assertRejected<IllegalStateException>(config) { config.reload() }
            assertTrue(error.message!!.contains("test.conf"), "应指出出错的文件：${error.message}")
            assertTrue(error.message!!.contains(key), "应指出出错的配置项：${error.message}")
        }
    }

    @Test
    fun `update keeps old values, drops extra keys, adds missing defaults`() {
        // 写入一份「旧版本」配置：缺少 bar、多出 obsolete 键、注释已过时。
        writeConfig(
            """
            obsolete="remove-me"
            # 过时的注释
            foo="old-foo"
            nested {
                value=7
            }
            """.trimIndent(),
        )

        val config = newConfig()
        config.reload()
        config.update()

        // 旧值保留
        assertEquals("old-foo", config.get("test.foo"))
        assertEquals(7, config.get("test.nested.value"))
        // 缺失的默认值补齐
        assertEquals(true, config.get("test.bar"))
        // 多余键被删除，注释被更新
        val text = readConfig()
        assertFalse(text.contains("obsolete"), "多余键应被移除")
        assertFalse(text.contains("过时的注释"), "注释应更新：$text")
    }

    @Test
    fun `map fields are user data, object sections are schema`() {
        writeConfig(
            """
            section { a = 11, obsolete = 1, tags { 7 = x } }
            groups {}
            """.trimIndent(),
            "groups.conf",
        )
        val config = HZLConfig("groups", tempDir) { GroupsConfig() }

        config.reload()

        val warn = logger.warns.singleOrNull() ?: error("应当只警告一次，实际：${logger.warns}")
        assertTrue(warn.contains("section.obsolete") && warn.contains("labels") && warn.contains("section.b"), warn)

        logger.warns.clear()
        config.update()

        assertEquals(emptyList<String>(), logger.warns, "缺失键（含 Map 字段）应全部补齐")
        val value = config.get()
        assertEquals(11, value.section.a)
        assertEquals(2, value.section.b)
        assertEquals(mapOf(7 to "x"), value.section.tags, "Map 字段应整体保留，不补默认键")
        assertTrue(value.groups.isEmpty(), "清空的 Map 不应补回默认条目")
        assertTrue(readConfig("groups.conf").contains("groups.groups"), "Map 字段的注释应保留")
    }

    @Test
    fun `events are fired after the cache is refreshed`() {
        val config = newConfig()
        val observed = mutableListOf<Pair<HZLConfigEvent, String>>()
        bindApi { observed += it to config.get().foo }

        config.reload()
        config.set("test.foo", "set-foo")
        writeConfig("foo=\"external-foo\"\n")
        config.update()

        assertEquals(
            listOf(
                HZLConfigLoadedEvent(config) to "default-foo",
                HZLConfigLoadedEvent(config) to "set-foo",
                HZLConfigUpdatedEvent(config) to "external-foo",
                HZLConfigLoadedEvent(config) to "external-foo",
            ),
            observed,
        )
    }

    @Test
    fun `listeners may write the config before the operation returns`() {
        val config = newConfig()
        bindApi { if (config.get().bar) config.set("test.bar", false) }

        for (operation in listOf(config::reload, config::update, { config.set("test.foo", "changed-foo") })) {
            writeConfig("bar=true\n")
            operation()
            assertFalse(config.get().bar, "监听器的写入应在操作返回前生效")
        }
    }

    @Test
    fun `config fails fast when the HyperZone API is not bound`() {
        clearApiProvider()

        assertThrows<IllegalStateException> { newConfig().reload() }
    }

    @Test
    fun `registry tracks configs and isolates batch failures`() {
        val config = newConfig()
        val other = newConfig("test-other")
        HZLConfigRegistry.register(newConfig())
        HZLConfigRegistry.register(config)
        assertSame(HZLConfigRegistry.get("test"), config, "id 重复时应覆盖旧实例")

        HZLConfigRegistry.register(other)
        assertEquals(setOf("test", "test-other"), HZLConfigRegistry.reloadAll().succeeded.toSet())
        val before = config.get()
        writeConfig("bar=\"not-a-boolean\"\n")
        events.clear()

        for ((succeeded, failed) in listOf(HZLConfigRegistry.reloadAll(), HZLConfigRegistry.updateAll())) {
            assertEquals(listOf("test-other"), succeeded)
            assertEquals(setOf("test"), failed.keys)
        }

        assertSame(before, config.get())
        assertEquals(
            listOf(HZLConfigLoadedEvent(other), HZLConfigUpdatedEvent(other), HZLConfigLoadedEvent(other)),
            events,
        )
        assertEquals(2, logger.warns.count { it.contains("配置 test 失败") })

        assertSame(HZLConfigRegistry.unregister("test"), config)
        assertNull(HZLConfigRegistry.get("test"))
    }
}
