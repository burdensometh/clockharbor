package clockharbor.service

import java.nio.file.Path

internal class Arguments(input: List<String>, valued: Set<String>, flags: Set<String> = emptySet()) {
    private val map: Map<String, String?>
    init {
        var index = 0
        val result = LinkedHashMap<String, String?>()
        while (index < input.size) {
            val argument = input[index++]
            require(argument.startsWith("--") && argument.length > 2) { "unexpected argument $argument" }
            val name = argument.substring(2)
            require(name in valued || name in flags) { "unknown option --$name" }
            require(!result.containsKey(name)) { "duplicate option --$name" }
            if (name in valued) {
                require(index < input.size && !input[index].startsWith("--")) { "--$name requires a value" }
                result[name] = input[index++]
            } else {
                result[name] = null
            }
        }
        map = result
    }

    fun path(name: String): Path = Path.of(required(name)).toAbsolutePath().normalize()
    fun required(name: String): String = requireNotNull(value(name)) { "--$name is required" }
    fun value(name: String): String? = map[name]
    fun flag(name: String): Boolean = map.containsKey(name)

    fun int(name: String, default: Int, range: IntRange): Int {
        return long(name, default.toLong(), range.first.toLong()..range.last.toLong()).toInt()
    }

    fun long(name: String, default: Long, range: LongRange): Long {
        val raw = value(name) ?: return default
        val parsed = requireNotNull(raw.toLongOrNull()) { "--$name must be an integer" }
        require(parsed in range) { "--$name must be within ${range.first}–${range.last}" }
        return parsed
    }
}
