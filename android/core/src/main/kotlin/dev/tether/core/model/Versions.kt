package dev.tether.core.model

/** "1.2.3" 또는 "1.2.3-test". 같은 숫자면 꼬리표가 붙은 쪽이 낮다. */
class Version private constructor(private val n: List<Long>, private val pre: String?) : Comparable<Version> {
    override fun compareTo(other: Version): Int {
        for (i in 0..2) n[i].compareTo(other.n[i]).let { if (it != 0) return it }
        return when {
            pre == other.pre -> 0
            pre == null -> 1
            other.pre == null -> -1
            else -> pre.compareTo(other.pre)
        }
    }

    companion object {
        fun parse(s: String): Version? {
            val core = s.trim().substringBefore('+')
            val n = core.substringBefore('-').split('.').map { it.toLongOrNull() ?: return null }
            return if (n.size == 3) Version(n, core.substringAfter('-', "").ifEmpty { null }) else null
        }
        /** 읽을 수 없는 버전은 문제 삼지 않는다. */
        fun lower(a: String, b: String): Boolean = (compare(a, b) ?: 0) < 0
        /** 둘 중 하나라도 읽을 수 없으면 null. */
        fun compare(a: String, b: String): Int? { return (parse(a) ?: return null).compareTo(parse(b) ?: return null) }
    }
}
