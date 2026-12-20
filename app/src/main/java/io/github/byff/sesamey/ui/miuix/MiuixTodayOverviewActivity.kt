package io.github.byff.sesamey.ui.miuix

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.byff.sesamey.util.FileUtil
import io.github.byff.sesamey.util.SpreadLimitState
import io.github.byff.sesamey.util.Status
import io.github.byff.sesamey.util.idMap.MiniGameTaskListMap
import io.github.byff.sesamey.util.idMap.UserIdMap
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 今日概览：一页看清风控限停、各模块今日运行情况、游戏任务今日次数。 */
class MiuixTodayOverviewActivity : MiuixBaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setAppContent {
            TodayOverviewScreen(this)
        }
    }
}

@Composable
fun TodayOverviewScreen(activity: MiuixTodayOverviewActivity) {
    val riskInfo = remember { readRiskInfo() }
    val moduleRuns = remember { readModuleRuns() }
    val gameTaskCounts = remember { readGameTaskCounts() }

    Scaffold(
        topBar = {
            LogTopBar(
                title = "今日概览",
                onBack = { activity.finish() }
            )
        },
        containerColor = MiuixTheme.colorScheme.surface
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 风控限停
            item {
                SectionCard(title = "风控限停") {
                    if (riskInfo.isEmpty()) {
                        Text("今日无风控限停记录", fontSize = 14.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    } else {
                        riskInfo.forEach { (uid, scenes) ->
                            val label = UserIdMap.getAccountLabel(uid) ?: uid
                            Text("「$label」", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            Text("  受限场景: ${scenes.joinToString(", ")}", fontSize = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                            Spacer(Modifier.height(4.dp))
                        }
                    }
                }
            }

            // 各模块今日运行
            item {
                SectionCard(title = "各模块今日运行") {
                    if (moduleRuns.isEmpty()) {
                        Text("今日暂无运行记录", fontSize = 14.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    } else {
                        moduleRuns.forEach { run ->
                            Text(run, fontSize = 12.sp)
                        }
                    }
                }
            }

            // 游戏任务今日次数
            item {
                SectionCard(title = "游戏任务今日次数") {
                    if (gameTaskCounts.isEmpty()) {
                        Text("今日暂无游戏任务记录", fontSize = 14.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    } else {
                        gameTaskCounts.forEach { (name, count) ->
                            Text("$name：$count 次", fontSize = 12.sp)
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

/** 风控信息：uid → 受限场景列表 */
private fun readRiskInfo(): Map<String, List<String>> {
    return SpreadLimitState.readToday()
}

/** 模块运行记录：从今日 runtime 日志提取模块名 + 首次/末次运行时间 + 运行次数 */
private fun readModuleRuns(): List<String> {
    val result = mutableListOf<String>()
    try {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
        val logFile = File(FileUtil.LOG_DIRECTORY_FILE, "runtime.$today.log")
        if (!logFile.exists()) {
            return result
        }
        val content = FileUtil.readFromFile(logFile) ?: return result
        // 日志格式：{d HH:mm:ss.SSS} {t}: {m}，提取 tag 为模块名的行
        val moduleTimes = LinkedHashMap<String, MutableList<String>>()
        for (line in content.lines()) {
            // 日志格式：{yyyy-MM-dd HH:mm:ss.SSS} tag: msg
            val closeBrace = line.indexOf("} ")
            if (closeBrace < 0) continue
            val time = line.substring(1, closeBrace).split(" ").getOrElse(1) { "?" }
            val afterBrace = line.substring(closeBrace + 2)
            val colonIdx = afterBrace.indexOf(": ")
            if (colonIdx < 0) continue
            val tag = afterBrace.substring(0, colonIdx).trim()
            // 只记录看起来像模块名的 tag（含大写字母，非纯日志标记）
            if (tag.length > 2 && tag.any { it.isUpperCase() } && !tag.startsWith("更新检测") && !tag.startsWith("dex")) {
                moduleTimes.getOrPut(tag) { mutableListOf() }.add(time)
            }
        }
        for ((tag, times) in moduleTimes) {
            val first = times.firstOrNull() ?: "?"
            val last = times.lastOrNull() ?: "?"
            val count = times.size
            result.add("$tag：首次 $first，末次 $last，共 $count 次")
        }
    } catch (t: Throwable) {
        // 读取失败不崩溃
    }
    return result
}

/** 游戏任务今日次数：任务名 → 今日已提交次数 */
private fun readGameTaskCounts(): Map<String, Int> {
    val result = LinkedHashMap<String, Int>()
    try {
        val map = MiniGameTaskListMap.getMap()
        if (map.isNullOrEmpty()) return result
        for ((name, listTitles) in map) {
            for (listTitle in listTitles) {
                val count = Status.getGameTaskSubmitCountToday("task|${MiniGameTaskListMap.key(name, listTitle)}")
                result[name] = count
            }
        }
    } catch (t: Throwable) {
        // 读取失败不崩溃
    }
    return result
}

/** 分组卡片容器 */
@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
    ) {
        Text(
            text = title,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            color = MiuixTheme.colorScheme.onBackground,
            modifier = Modifier.padding(bottom = 8.dp)
        )
        CardColumn {
            content()
        }
    }
}
