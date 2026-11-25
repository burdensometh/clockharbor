package clockharbor.calendar

internal class CronField private constructor(
    private val first: Int,
    private val last: Int,
    private val bits: Long,
    val wildcard: Boolean,
) {
    operator fun contains(value: Int): Boolean {
        return value in first..last && (bits and (1L shl value)) != 0L
    }

    fun members(): IntArray = (first..last).filter { it in this }.toIntArray()

    companion object {
        fun parse(text: String, first: Int, last: Int, name: String): CronField {
            require(text.isNotEmpty() && text.length <= 192) { "invalid $name field length" }
            var bits = 0L
            val terms = text.split(",")
            require(terms.none { it.isEmpty() }) { "empty list term in $name" }
            require(terms.size == 1 || terms.none { it.startsWith("*") }) {
                "wildcard cannot be combined with a list in $name"
            }

            for (term in terms) {
                val pieces = term.split("/")
                require(pieces.size in 1..2) { "invalid step in $name: $term" }
                val span = pieces[0]
                val step = if (pieces.size == 2) {
                    number(pieces[1], 1, last - first + 1, "$name step")
                } else {
                    1
                }
                val interval = when {
                    span == "*" -> first..last
                    '-' in span -> range(span, first, last, name)
                    else -> {
                        require(pieces.size == 1) { "step requires a range or wildcard in $name" }
                        val value = number(span, first, last, name)
                        value..value
                    }
                }
                for (value in interval step step) {
                    bits = bits or (1L shl value)
                }
            }
            require(bits != 0L) { "empty $name field" }
            return CronField(first, last, bits, text == "*")
        }

        private fun range(text: String, first: Int, last: Int, name: String): IntRange {
            val values = text.split("-")
            require(values.size == 2) { "invalid $name range: $text" }
            val begin = number(values[0], first, last, name)
            val end = number(values[1], first, last, name)
            require(begin <= end) { "descending $name range: $text" }
            return begin..end
        }

        private fun number(text: String, first: Int, last: Int, name: String): Int {
            require(text.isNotEmpty() && text.all { it in '0'..'9' }) { "invalid $name number: $text" }
            val value = text.toIntOrNull()
            require(value != null && value in first..last) { "$name value outside $first..$last: $text" }
            return value
        }
    }
}
