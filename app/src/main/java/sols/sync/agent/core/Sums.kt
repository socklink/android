package sols.sync.agent.core

import java.math.BigDecimal
import java.math.MathContext

/** Reads "12 times 7" or "15% of 80". A language model should never do sums. */
object Sums {
    class Sum(val typed: String, val result: String)

    private val WORDS = listOf(
        "multiplied by|times" to "*", "divided by|over" to "/", "to the power of" to "^", "plus|added to" to "+", "minus|less" to "-",
        "percent of|% of" to "%*", "percent" to "%", "squared" to "^2", "cubed" to "^3",
    )

    /** Null when [text] is anything else than a sum. */
    fun read(text: String): Sum? {
        var s = text.lowercase().trimEnd('?', '.', '=', ' ')
        for ((said, sign) in WORDS) s = s.replace(Regex("(?<![a-z])(?:$said)(?![a-z])"), " $sign ")
        s = s.replace(Regex("(?<=[\\d)]) *[x×] *(?=[\\d(])"), "*").replace("÷", "/").replace("−", "-").replace(Regex("(?<=\\d),(?=\\d{3}\\b)"), "").replace(" ", "")
        if (!s.matches(Regex("[-\\d.(][-\\d.+*/()^%]*")) || !s.drop(1).contains(Regex("[-+*/^%]"))) return null
        // "2026-12-24" and "555-1234" are no sums.
        if (text.trim().matches(Regex("\\d{3,}(-\\d{2,})+\\W*"))) return null
        val value = runCatching { Reader(s).all() }.getOrNull() ?: return null
        return Sum(s, value.round(MathContext(10)).stripTrailingZeros().toPlainString())
    }

    private class Reader(private val s: String) {
        private var at = 0
        private fun eat(c: Char) = (at < s.length && s[at] == c).also { if (it) at++ }

        fun all() = sum().also { require(at == s.length) }

        private fun sum(): BigDecimal {
            var v = product()
            while (true) v = if (eat('+')) v + product() else if (eat('-')) v - product() else return v
        }

        private fun product(): BigDecimal {
            var v = power()
            while (true) v = if (eat('*')) v * power() else if (eat('/')) v.divide(power(), MathContext.DECIMAL64) else return v
        }

        private fun power(): BigDecimal {
            if (eat('-')) return power().negate()
            var v = number()
            while (eat('%')) v = v.divide(BigDecimal(100))
            return if (eat('^')) v.pow(power().intValueExact().also { require(it in 0..99) }) else v
        }

        private fun number(): BigDecimal {
            if (eat('(')) return sum().also { require(eat(')')) }
            val start = at
            while (at < s.length && (s[at].isDigit() || s[at] == '.')) at++
            return BigDecimal(s.substring(start, at))
        }
    }
}
