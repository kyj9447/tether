package dev.tether.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.tether.core.model.*
import dev.tether.core.rpc.RpcException
import dev.tether.core.sync.ConnState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

private const val EVERY_MS = 2_000L
private const val KEEP = 60

/** 메모리를 쓰는 쪽. 합은 언제나 [total] 이다. */
data class MemorySplit(val total: Long, val model: Long, val kv: Long, val other: Long, val rest: Long, val estimated: Boolean) {
    val free get() = (total - model - kv - other - rest).coerceAtLeast(0)
    val tether get() = model + kv + other
}

/** GPU 전용 메모리는 RAM 에 들어 있지 않으므로 더한다. 내장 GPU 가 빌려 쓰는 몫은 이미 RAM 에 들어 있다. */
fun memorySplit(m: Monitor): MemorySplit {
    val total = m.memory.total + m.gpus.sumOf { it.total ?: 0 }
    val used = (m.memory.total - m.memory.available).coerceAtLeast(0) + m.gpus.sumOf { it.used ?: 0 }
    val live = m.instances.map { it.memory }.filter { it.measured }
    val model = live.sumOf { it.model ?: 0 }; val kv = live.sumOf { it.kv ?: 0 }
    val other = (maxOf(m.memory.tether, model + kv) - model - kv)
    val guess = m.instances.any { it.state == "ready" && (!it.memory.measured || !it.memory.splitMeasured) }
    return MemorySplit(total, model, kv, other, (used - model - kv - other).coerceAtLeast(0), guess)
}

private class Series(val model: Color, val kv: Color, val other: Color)
@Composable private fun series() = if (MaterialTheme.colorScheme.background.red < .5f) Series(Color(0xFF338CED), Color(0xFFE76624), Color(0xFF00A888)) else Series(Color(0xFF257DE0), Color(0xFFF47230), Color(0xFF00B894))

/** 서버의 CPU·GPU·NPU 와 메모리를 2초마다 그린다. 화면이 보일 때만 묻는다. */
@Composable
fun MonitorScreen() {
    val active = LocalProfile.current; val conn by active.session.conn.collectAsStateWithLifecycle(); val online = conn is ConnState.Online
    val samples = remember { mutableStateListOf<Monitor>() }; var error by remember { mutableStateOf<String?>(null) }
    val life = LocalLifecycleOwner.current
    LaunchedEffect(online) {
        if (online) life.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                try { samples += active.session.requireApi().monitor(); if (samples.size > KEEP) samples.removeAt(0); error = null }
                catch (e: CancellationException) { throw e } catch (e: RpcException) { error = describe(e) }
                delay(EVERY_MS)
            }
        }
    }
    Page("상태 모니터") {
        ConnBanner(active)
        error?.takeIf { online }?.let { Notice(it, error = true) }
        val m = samples.lastOrNull()
        if (m == null) { if (online && error == null) Row(verticalAlignment = Alignment.CenterVertically) { Spinner(); Spacer(Modifier.width(10.dp)); Hint("재는 중") }; return@Page }
        MemoryCard(m)
        Usage("CPU", null, samples.map { it.cpu })
        m.gpus.forEachIndexed { i, g ->
            val own = g.total?.takeIf { it > 0 }?.let { "${if (g.integrated) "전용" else "VRAM"} ${bytes(g.used)} / ${bytes(it)}" }; val shared = g.sharedTotal?.takeIf { it > 0 }?.let { "RAM 공유 ${bytes(g.sharedUsed)} / ${bytes(it)}" }
            Usage("GPU", listOfNotNull(g.name, own, shared).joinToString("\n"), samples.map { it.gpus.getOrNull(i)?.percent })
        }
        m.npu?.let { n -> Usage("NPU", n.name, samples.map { it.npu?.percent }) }
        Label("실행 중인 모델")
        val live = m.instances.filter { it.state != "stopped" && it.state != "failed" }
        if (live.isEmpty() && m.media == null) Hint("켜져 있는 모델이 없습니다.")
        live.forEach { InstancePanel(it) }
        m.media?.let { Panel { Text("이미지·영상 생성 중", style = MaterialTheme.typography.titleSmall); Pair2("메모리", bytes(it.memory)) } }
        m.disk?.let { Hint("저장 공간 ${bytes(it.free)} 남음 / ${bytes(it.total)}") }
    }
}

@Composable
private fun InstancePanel(i: MonitorInstance) = Panel {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Text(i.model.ifBlank { i.name }, style = MaterialTheme.typography.titleSmall); Hint(listOfNotNull(i.engine, deviceLabel(i.device), i.profiles.joinToString(", ").takeIf { it.isNotEmpty() && it != i.model }).joinToString(", ")) }
        Hint(if (i.activeTurns > 0) "작업 ${i.activeTurns}개" else stateLabel(i.state))
    }
    val mem = i.memory; val about = if (mem.measured && mem.splitMeasured) "" else "약 "
    if (mem.total == null) Hint("메모리를 알 수 없습니다.")
    else {
        Pair2("모델", mem.model?.let { about + bytes(it) } ?: "알 수 없음"); Pair2("KV 캐시", mem.kv?.let { about + bytes(it) } ?: "알 수 없음")
        mem.other?.takeIf { it > 0 }?.let { Pair2("그 밖", bytes(it)) }
        Pair2("합계", (if (mem.measured) "" else "약 ") + bytes(mem.total))
    }
}

@Composable
private fun MemoryCard(m: Monitor) {
    val s = memorySplit(m); val x = series(); val c = MaterialTheme.colorScheme
    Panel {
        Row(verticalAlignment = Alignment.Bottom) {
            Column(Modifier.weight(1f)) { Text("메모리", style = MaterialTheme.typography.titleMedium); Hint(if (m.gpus.any { (it.total ?: 0) > 0 }) "RAM 과 GPU 전용 메모리의 합" else "RAM") }
            Text("${bytes(s.total - s.free)} / ${bytes(s.total)}", style = MaterialTheme.typography.titleMedium)
        }
        val parts = listOf(Triple("모델", s.model, x.model), Triple("KV 캐시", s.kv, x.kv), Triple("Tether 그 밖", s.other, x.other), Triple("다른 프로그램", s.rest, c.outline))
        Row(Modifier.fillMaxWidth().height(22.dp).clip(RoundedCornerShape(4.dp)).semantics { contentDescription = "메모리 사용" }, Arrangement.spacedBy(2.dp)) {
            parts.filter { it.second * 300 > s.total }.forEach { (_, n, color) -> Box(Modifier.weight(n.toFloat()).fillMaxHeight().background(color)) }
            if (s.free > 0) Box(Modifier.weight(s.free.toFloat()).fillMaxHeight().background(c.surfaceContainerHighest))
        }
        (parts + Triple("남음", s.free, c.surfaceContainerHighest)).forEach { (name, n, color) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).clip(RoundedCornerShape(3.dp)).background(color)); Spacer(Modifier.width(10.dp))
                Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium); Text((if (s.estimated && (name == "모델" || name == "KV 캐시") && n > 0) "약 " else "") + bytes(n), style = MaterialTheme.typography.bodyMedium)
            }
        }
        HorizontalDivider(color = c.outlineVariant)
        Row { Text("Tether 합계", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall); Text(bytes(s.tether), style = MaterialTheme.typography.titleSmall) }
        if (s.estimated) Hint("백엔드가 나눠 알려 주지 않아 모델과 KV 캐시는 계산한 값입니다.")
    }
}

/** 최근 2분의 사용률. 그래프를 누르면 그때의 값을 보인다. 세로축은 언제나 0~100% 다. */
@Composable
private fun Usage(title: String, detail: String?, values: List<Double?>) {
    val c = MaterialTheme.colorScheme; val line = series().model
    var picked by remember { mutableStateOf<Int?>(null) }
    // 오른쪽 끝이 지금이다. 아직 재지 않은 왼쪽은 비운다
    val slots = List(KEEP - values.size) { null } + values
    val now = values.lastOrNull(); val at = picked?.takeIf { slots[it] != null }
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Text(title, style = MaterialTheme.typography.titleMedium); detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, overflow = TextOverflow.Ellipsis) } }
            Column(horizontalAlignment = Alignment.End) { Text((if (at != null) slots[at] else now)?.let { "%.0f%%".format(it) } ?: "알 수 없음", style = if (now == null) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.headlineSmall); if (at != null) Hint("${(KEEP - 1 - at) * EVERY_MS / 1000}초 전") }
        }
        if (now != null) {
            Canvas(Modifier.fillMaxWidth().height(64.dp).pointerInput(Unit) { detectTapGestures { o -> val i = (o.x / size.width.toFloat() * (KEEP - 1) + .5f).toInt().coerceIn(0, KEEP - 1); picked = if (picked == i) null else i } }) {
                fun x(i: Int) = size.width * i / (KEEP - 1)
                fun y(v: Double) = (size.height * (1 - v.coerceIn(0.0, 100.0) / 100)).toFloat()
                for (g in listOf(0.0, 50.0, 100.0)) drawLine(c.outlineVariant, Offset(0f, y(g)), Offset(size.width, y(g)), 1f)
                val p = Path(); val fill = Path(); var first = -1; var last = -1
                slots.forEachIndexed { i, v -> if (v != null) { if (first < 0) { first = i; p.moveTo(x(i), y(v)); fill.moveTo(x(i), size.height); fill.lineTo(x(i), y(v)) } else { p.lineTo(x(i), y(v)); fill.lineTo(x(i), y(v)) }; last = i } }
                if (last > first) { fill.lineTo(x(last), size.height); fill.close(); drawPath(fill, line.copy(alpha = .1f)); drawPath(p, line, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)) }
                (at ?: last).takeIf { it >= 0 }?.let { i ->
                    if (at != null) drawLine(c.outline, Offset(x(i), 0f), Offset(x(i), size.height), 1f)
                    val o = Offset(x(i).coerceIn(4.dp.toPx(), size.width - 4.dp.toPx()), y(slots[i]!!)); drawCircle(c.surfaceContainerLow, 6.dp.toPx(), o); drawCircle(line, 4.dp.toPx(), o)
                }
            }
            Row { Hint("2분 전", Modifier.weight(1f)); Hint("지금") }
        }
    }
}
