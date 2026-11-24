package com.fantaysea.clan.data

import android.content.Context
import android.content.SharedPreferences
import com.fantaysea.clan.data.model.SessionRole

/**
 * 待结束会话的本地持久化队列（写前日志）。
 *
 * 设计动机：进程被 SIGKILL / 系统直接回收时，任何生命周期钩子都可能不执行，
 * `endSession` REST 无法发出，服务端会话残留。因此采取"会话建立即同步落盘、
 * 确认结束后才删除"的写前策略：把"异常退出补发"转化为"下次冷启动/重连扫描"。
 *
 * 存储用独立 SharedPreferences 文件而非 AppPreferences（DataStore 异步写，
 * 崩溃时无法保证刷盘）；所有写操作用 [SharedPreferences.Editor.commit] 同步落盘。
 */
open class PendingSessionStore(context: Context?) {

    /** 延迟初始化：noOp/inMemory 子类 override 了全部访问方法，永远不会触发 Context 访问。 */
    protected open val prefs: SharedPreferences by lazy {
        checkNotNull(context) { "PendingSessionStore 需要 Context" }
            .applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    /** 会话建立（activeSession 变为非 null）时入队；幂等，已存在时不重置入队时间。 */
    open fun add(sessionId: String, role: SessionRole) {
        if (sessionId.isBlank()) return
        if (prefs.contains(key(sessionId))) return
        prefs.edit()
            .putString(key(sessionId), encode(role, System.currentTimeMillis(), 0))
            .commit()
    }

    open fun all(): List<PendingEnd> = prefs.all
        .filterKeys { it.startsWith(KEY_PREFIX) }
        .mapNotNull { (storedKey, raw) ->
            val sessionId = storedKey.removePrefix(KEY_PREFIX)
            val value = raw as? String ?: return@mapNotNull null
            decode(value)?.copy(sessionId = sessionId)
        }

    /** 补发失败时递增重试次数；记录不存在时无操作。 */
    open fun bumpAttempt(sessionId: String) {
        val raw = prefs.getString(key(sessionId), null) ?: return
        val current = decode(raw) ?: return
        prefs.edit()
            .putString(key(sessionId), encode(current.role, current.enqueuedAtMs, current.attempts + 1))
            .commit()
    }

    /** 仅在服务端确认会话终态（endSession 成功 / SESSION_ENDED / 对账终态）后调用。 */
    open fun remove(sessionId: String) {
        prefs.edit().remove(key(sessionId)).commit()
    }

    data class PendingEnd(
        val sessionId: String,
        val role: SessionRole,
        val enqueuedAtMs: Long,
        val attempts: Int,
    )

    companion object {
        private const val PREFS_NAME = "clan_pending_sessions"
        private const val KEY_PREFIX = "pending_"
        private const val SEPARATOR = '|'

        private fun key(sessionId: String) = KEY_PREFIX + sessionId

        private fun encode(role: SessionRole, enqueuedAtMs: Long, attempts: Int): String =
            "${role.name}$SEPARATOR$enqueuedAtMs$SEPARATOR$attempts"

        private fun decode(raw: String): PendingEnd? {
            val parts = raw.split(SEPARATOR)
            if (parts.size != 3) return null
            val role = runCatching { SessionRole.valueOf(parts[0]) }.getOrNull() ?: return null
            val enqueuedAtMs = parts[1].toLongOrNull() ?: return null
            val attempts = parts[2].toIntOrNull() ?: return null
            return PendingEnd("", role, enqueuedAtMs, attempts)
        }

        /** 无落盘实现：测试或未注入持久化层时使用。 */
        fun noOp(): PendingSessionStore = NoOpStore()

        /** 内存实现：单元测试断言用。 */
        fun inMemory(): PendingSessionStore = InMemoryStore()
    }

    /** 访问方法全部 override，prefs 永不初始化，因此可传 null Context。 */
    private class NoOpStore : PendingSessionStore(null) {
        override fun add(sessionId: String, role: SessionRole) = Unit
        override fun all(): List<PendingEnd> = emptyList()
        override fun bumpAttempt(sessionId: String) = Unit
        override fun remove(sessionId: String) = Unit
    }

    private class InMemoryStore : PendingSessionStore(null) {
        private val items = LinkedHashMap<String, PendingEnd>()

        override fun add(sessionId: String, role: SessionRole) {
            if (sessionId.isBlank()) return
            items.putIfAbsent(sessionId, PendingEnd(sessionId, role, System.currentTimeMillis(), 0))
        }

        override fun all(): List<PendingEnd> = items.values.toList()

        override fun bumpAttempt(sessionId: String) {
            val current = items[sessionId] ?: return
            items[sessionId] = current.copy(attempts = current.attempts + 1)
        }

        override fun remove(sessionId: String) {
            items.remove(sessionId)
        }
    }
}
