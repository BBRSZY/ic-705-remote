package com.ic705.app.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 静态资源防崩溃红线单测：
 * 扫描 main + generic / bodycam 合并后的 dimens 与所有 layout XML，
 * 确保任意视图的 autoSizeMinTextSize 严格小于 autoSizeMaxTextSize，
 * 杜绝 AppCompatTextViewAutoSizeHelper 在真机 inflate 阶段抛出 IllegalArgumentException 闪退。
 */
class LayoutAutoSizeSafetyTest {

    @Test
    fun allFlavorsKeepAutoSizeMinStrictlyLessThanMax() {
        val srcRoot = locateAppUiSrcDir()
        val flavors = listOf("bodycam", "generic")
        for (flavor in flavors) {
            val dimens = loadMergedDimens(srcRoot, flavor)
            val layouts = loadMergedLayouts(srcRoot, flavor)
            assertTrue("Expected layout files for flavor=$flavor", layouts.isNotEmpty())

            var checkedCount = 0
            for ((name, file) in layouts) {
                val content = file.readText(Charsets.UTF_8)
                val tagRegex = Regex("<[A-Za-z0-9_.]+\\b[^>]*?>", setOf(RegexOption.DOT_MATCHES_ALL))
                for (tagMatch in tagRegex.findAll(content)) {
                    val tag = tagMatch.value
                    val minRaw = Regex("""app:autoSizeMinTextSize="([^"]+)"""").find(tag)?.groupValues?.get(1)
                    val maxRaw = Regex("""app:autoSizeMaxTextSize="([^"]+)"""").find(tag)?.groupValues?.get(1)
                    if (minRaw == null || maxRaw == null) continue

                    val minVal = resolveSpOrDp(minRaw, dimens, "$flavor/$name")
                    val maxVal = resolveSpOrDp(maxRaw, dimens, "$flavor/$name")
                    assertTrue(
                        "[$flavor] $name has invalid autoSize range: min=$minRaw($minVal) >= max=$maxRaw($maxVal)",
                        minVal > 0f && minVal < maxVal
                    )
                    checkedCount++
                }
            }
            assertTrue("Expected autoSize pairs to be verified for flavor=$flavor", checkedCount > 0)
        }
    }

    private fun locateAppUiSrcDir(): File {
        val candidates = listOf(
            File("src"),
            File("app-ui/src"),
            File("android-app/app-ui/src")
        )
        return candidates.firstOrNull { File(it, "main/res/layout").isDirectory }
            ?: error("Could not locate app-ui/src from ${File(".").absolutePath}")
    }

    private fun loadMergedDimens(srcRoot: File, flavor: String): Map<String, String> {
        val merged = LinkedHashMap<String, String>()
        val dimenRegex = Regex("""<dimen\s+name="([^"]+)">([^<]+)</dimen>""")
        for (sourceSet in listOf("main", flavor)) {
            val valuesDir = File(srcRoot, "$sourceSet/res/values")
            if (!valuesDir.isDirectory) continue
            valuesDir.listFiles { f -> f.isFile && f.name.endsWith(".xml") }
                ?.sortedBy { it.name }
                ?.forEach { file ->
                    val text = file.readText(Charsets.UTF_8)
                    for (m in dimenRegex.findAll(text)) {
                        merged[m.groupValues[1]] = m.groupValues[2].trim()
                    }
                }
        }
        return merged
    }

    private fun loadMergedLayouts(srcRoot: File, flavor: String): Map<String, File> {
        val merged = LinkedHashMap<String, File>()
        for (sourceSet in listOf("main", flavor)) {
            val layoutDir = File(srcRoot, "$sourceSet/res/layout")
            if (!layoutDir.isDirectory) continue
            layoutDir.listFiles { f -> f.isFile && f.name.endsWith(".xml") }
                ?.sortedBy { it.name }
                ?.forEach { file -> merged[file.name] = file }
        }
        return merged
    }

    private fun resolveSpOrDp(raw: String, dimens: Map<String, String>, ctx: String, depth: Int = 0): Float {
        check(depth < 8) { "Cyclic dimen reference: $raw in $ctx" }
        val trimmed = raw.trim()
        if (trimmed.startsWith("@dimen/")) {
            val key = trimmed.removePrefix("@dimen/")
            val target = dimens[key] ?: error("Missing @dimen/$key referenced in $ctx")
            return resolveSpOrDp(target, dimens, ctx, depth + 1)
        }
        val numStr = trimmed.removeSuffix("sp").removeSuffix("dp").removeSuffix("dip").removeSuffix("px")
        return numStr.toFloatOrNull()
            ?: error("Unsupported dimen value '$raw' in $ctx")
    }
}
