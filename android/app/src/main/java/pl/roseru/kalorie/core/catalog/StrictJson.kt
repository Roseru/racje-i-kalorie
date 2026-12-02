package pl.roseru.kalorie.core.catalog

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.core.StreamReadConstraints
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

class CatalogError(val code: String) : IllegalArgumentException(code)

/** Reads one strict JSON object into the existing Android JSON model. */
object StrictJson {
    private const val MAX_DEPTH = 64
    private const val MAX_INTEGER_CHARS = 19

    // Protocol-specific callers bound the input bytes. Keep Jackson's structural limit
    // and apply the existing number and text rules below.
    private val reader = JsonFactory.builder().streamReadConstraints(
        StreamReadConstraints.builder()
            .maxNestingDepth(MAX_DEPTH + 1)
            .maxStringLength(Int.MAX_VALUE)
            .maxNameLength(Int.MAX_VALUE)
            .maxNumberLength(Int.MAX_VALUE)
            .build(),
    ).build()

    fun read(bytes: ByteArray): JSONObject = try {
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        reader.createParser(text).use { parser ->
            if (parser.nextToken() != JsonToken.START_OBJECT) invalid()
            val root = value(parser, depth = 0) as JSONObject
            if (parser.nextToken() != null) invalid()
            root
        }
    } catch (error: CatalogError) {
        throw error
    } catch (_: Exception) {
        invalid()
    }

    fun canonical(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") { key -> JSONObject.quote(key) + ":" + canonical(value.get(key)) }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
        is String -> JSONObject.quote(value)
        is Boolean -> value.toString()
        is Number -> BigDecimal(value.toString()).toPlainString()
        else -> throw CatalogError("catalog_json")
    }
    private fun value(parser: JsonParser, depth: Int): Any {
        if (depth > MAX_DEPTH) invalid()
        return when (parser.currentToken()) {
            JsonToken.START_OBJECT -> JSONObject().apply {
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    if (parser.currentToken() != JsonToken.FIELD_NAME) invalid()
                    val name = scalarString(parser.currentName())
                    if (has(name)) throw CatalogError("catalog_json_duplicate")
                    parser.nextToken()
                    put(name, value(parser, depth + 1))
                }
            }
            JsonToken.START_ARRAY -> JSONArray().apply {
                while (parser.nextToken() != JsonToken.END_ARRAY) put(value(parser, depth + 1))
            }
            JsonToken.VALUE_STRING -> scalarString(parser.text)
            JsonToken.VALUE_TRUE -> true
            JsonToken.VALUE_FALSE -> false
            JsonToken.VALUE_NULL -> JSONObject.NULL
            JsonToken.VALUE_NUMBER_INT -> integer(parser.text)
            JsonToken.VALUE_NUMBER_FLOAT -> {
                val lexeme = parser.text
                val integralLength = lexeme.indexOfFirst { it == '.' || it == 'e' || it == 'E' }
                if (integralLength > MAX_INTEGER_CHARS) invalid()
                throw CatalogError("catalog_decimal")
            }
            else -> invalid()
        }
    }

    private fun integer(lexeme: String): Number {
        if (lexeme.length > MAX_INTEGER_CHARS) invalid()
        // org.json preserves its platform-specific representation of negative zero
        // and of the unsigned 19-digit values beyond Long.MAX_VALUE.
        if (lexeme == "-0") return JSONTokener(lexeme).nextValue() as Number
        lexeme.toIntOrNull()?.let { return it }
        lexeme.toLongOrNull()?.let { return it }
        return JSONTokener(lexeme).nextValue() as Number
    }

    private fun scalarString(text: String): String {
        text.forEachIndexed { index, char ->
            if (char.isHighSurrogate() && text.getOrNull(index + 1)?.isLowSurrogate() != true) invalid()
            if (char.isLowSurrogate() && text.getOrNull(index - 1)?.isHighSurrogate() != true) invalid()
        }
        return text
    }

    private fun invalid(): Nothing = throw CatalogError("catalog_json")
}
