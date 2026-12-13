package com.mapconductor.geopackage.sqlite

/*
 * Just enough of SQLite's CREATE TABLE and CREATE INDEX to read rows: column
 * names and order, the column that is the rowid, and which columns each index
 * is built on. Constraints the reader has no use for -- CHECK, REFERENCES,
 * GENERATED, ON CONFLICT -- are skipped, not checked.
 *
 * js-sdk-core's `SqliteSchema.ts` is the same code.
 */

/** A column as its table declares it. */
data class SqliteColumn(
    val name: String,
    /** The declared type as written, `""` when there is none. */
    val type: String,
    /** The DEFAULT, when it is a literal; rows written before ALTER TABLE ADD COLUMN take it. */
    val defaultValue: Any?,
)

/** A column of an index, in key order. */
data class SqliteIndexColumn(
    val name: String,
    val descending: Boolean,
)

internal class ParsedTable(
    val columns: List<SqliteColumn>,
    /** The INTEGER PRIMARY KEY column, which the record stores as NULL; null when there is none. */
    val rowidColumn: String?,
    val withoutRowid: Boolean,
    /** The column lists behind `sqlite_autoindex_<table>_1`, `_2`, ... in that order. */
    val autoIndexes: List<List<SqliteIndexColumn>>,
)

internal class ParsedIndex(
    val columns: List<SqliteIndexColumn>,
    /** The index has a WHERE clause: it holds only some rows, so a lookup through it would miss the others. */
    val partial: Boolean,
)

private enum class Kind { WORD, QUOTED, STRING, NUMBER, PUNCT }

private class Token(
    val kind: Kind,
    val text: String,
)

private fun tokenize(sql: String): List<Token> {
    val tokens = ArrayList<Token>()
    var i = 0
    while (i < sql.length) {
        val c = sql[i]
        when {
            c.isWhitespace() -> i++
            c == '-' && sql.getOrNull(i + 1) == '-' -> {
                while (i < sql.length && sql[i] != '\n') i++
            }
            c == '/' && sql.getOrNull(i + 1) == '*' -> {
                val end = sql.indexOf("*/", i + 2)
                i = if (end < 0) sql.length else end + 2
            }
            c == '"' || c == '`' || c == '\'' -> {
                val text = StringBuilder()
                i++
                while (i < sql.length) {
                    if (sql[i] == c) {
                        if (sql.getOrNull(i + 1) == c) {
                            text.append(c)
                            i += 2
                            continue
                        }
                        i++
                        break
                    }
                    text.append(sql[i++])
                }
                tokens.add(Token(if (c == '\'') Kind.STRING else Kind.QUOTED, text.toString()))
            }
            c == '[' -> {
                val end = sql.indexOf(']', i).let { if (it < 0) sql.length else it }
                tokens.add(Token(Kind.QUOTED, sql.substring(i + 1, end)))
                i = end + 1
            }
            c.isDigit() || (c == '.' && sql.getOrNull(i + 1)?.isDigit() == true) -> {
                val match = NUMBER.find(sql, i)?.takeIf { it.range.first == i }
                val text = match?.value ?: c.toString()
                tokens.add(Token(Kind.NUMBER, text))
                i += text.length
            }
            c.isLetter() || c == '_' || c.code >= 0x80 -> {
                var end = i
                while (end < sql.length &&
                    (sql[end].isLetterOrDigit() || sql[end] == '_' || sql[end] == '$' || sql[end].code >= 0x80)
                ) {
                    end++
                }
                tokens.add(Token(Kind.WORD, sql.substring(i, end)))
                i = end
            }
            else -> {
                tokens.add(Token(Kind.PUNCT, c.toString()))
                i++
            }
        }
    }
    return tokens
}

private val NUMBER = Regex("(?i)0x[0-9a-f]+|[0-9]*\\.?[0-9]+(e[+-]?[0-9]+)?")

private fun Token?.isWord(word: String): Boolean =
    this != null && kind == Kind.WORD && text.equals(word, ignoreCase = true)

private fun Token?.isPunct(text: String): Boolean = this != null && kind == Kind.PUNCT && this.text == text

/** The tokens between the parenthesis at [open] and its match, split at top-level commas. */
private fun splitParenthesized(
    tokens: List<Token>,
    open: Int,
): Pair<List<List<Token>>, Int> {
    val items = ArrayList<List<Token>>()
    var current = ArrayList<Token>()
    var depth = 0
    for (i in open until tokens.size) {
        val token = tokens[i]
        when {
            token.isPunct("(") -> {
                if (depth > 0) current.add(token)
                depth++
            }
            token.isPunct(")") -> {
                depth--
                if (depth == 0) {
                    items.add(current)
                    return items to i
                }
                current.add(token)
            }
            depth == 1 && token.isPunct(",") -> {
                items.add(current)
                current = ArrayList()
            }
            else -> current.add(token)
        }
    }
    throw SqliteFormatException("unbalanced parentheses in the schema")
}

private val COLUMN_CONSTRAINT_WORDS =
    setOf(
        "CONSTRAINT", "PRIMARY", "NOT", "NULL", "UNIQUE", "CHECK",
        "DEFAULT", "COLLATE", "REFERENCES", "GENERATED", "AS",
    )

private val TABLE_CONSTRAINT_WORDS = setOf("CONSTRAINT", "PRIMARY", "UNIQUE", "CHECK", "FOREIGN")

/** A list of indexed columns: `a`, `b DESC`, `c COLLATE NOCASE ASC`. */
private fun indexedColumns(items: List<List<Token>>): List<SqliteIndexColumn> =
    items.map { item ->
        val name = item.firstOrNull()
        if (name == null || (name.kind != Kind.WORD && name.kind != Kind.QUOTED) || item.any { it.isPunct("(") }) {
            throw SqliteFormatException("an index on an expression cannot be read")
        }
        SqliteIndexColumn(name.text, item.any { it.isWord("DESC") })
    }

private fun literal(
    tokens: List<Token>,
    at: Int,
): Any? {
    var i = at
    var negative = false
    if (tokens.getOrNull(i).isPunct("(")) i++
    if (tokens.getOrNull(i).isPunct("-") || tokens.getOrNull(i).isPunct("+")) {
        negative = tokens[i].text == "-"
        i++
    }
    val token = tokens.getOrNull(i) ?: return null
    return when (token.kind) {
        Kind.NUMBER -> {
            val text = token.text
            val value: Number =
                when {
                    text.startsWith("0x", ignoreCase = true) -> text.substring(2).toLong(16)
                    else -> text.toLongOrNull() ?: text.toDouble()
                }
            when (value) {
                is Long -> if (negative) -value else value
                else -> if (negative) -value.toDouble() else value.toDouble()
            }
        }
        Kind.STRING -> token.text
        else -> null
    }
}

/** Reads a `CREATE TABLE` statement as stored in `sqlite_schema.sql`. */
internal fun parseCreateTable(sql: String): ParsedTable {
    val tokens = tokenize(sql)
    val open = tokens.indexOfFirst { it.isPunct("(") }
    if (open < 0) throw SqliteFormatException("CREATE TABLE ... AS SELECT cannot be read")
    val (items, end) = splitParenthesized(tokens, open)
    val trailer = tokens.subList(end + 1, tokens.size)
    val withoutRowid =
        trailer.indices.any {
            trailer[it].isWord("WITHOUT") && trailer.getOrNull(it + 1).isWord("ROWID")
        }

    val columns = ArrayList<SqliteColumn>()
    val autoIndexes = ArrayList<List<SqliteIndexColumn>>()
    var rowidColumn: String? = null

    fun addAutoIndex(key: List<SqliteIndexColumn>) {
        val same =
            autoIndexes.any { existing ->
                existing.size == key.size &&
                    existing.indices.all {
                        existing[it].name.equals(key[it].name, ignoreCase = true) &&
                            existing[it].descending == key[it].descending
                    }
            }
        if (!same) autoIndexes.add(key)
    }

    fun primaryKey(
        key: List<SqliteIndexColumn>,
        descending: Boolean,
    ) {
        val column = if (key.size == 1) columns.find { it.name.equals(key[0].name, ignoreCase = true) } else null
        // "INTEGER PRIMARY KEY DESC" on the column itself is not an alias,
        // a quirk SQLite keeps for compatibility; as a table constraint it is.
        if (!withoutRowid && column != null && column.type.equals("INTEGER", ignoreCase = true) && !descending) {
            rowidColumn = column.name
        } else if (!withoutRowid) {
            addAutoIndex(key)
        }
    }

    for (item in items) {
        if (item.isEmpty()) continue
        val head = item[0]
        if (head.kind == Kind.WORD && head.text.uppercase() in TABLE_CONSTRAINT_WORDS) {
            var i = 0
            if (item[i].isWord("CONSTRAINT")) i += 2
            if (item.getOrNull(i).isWord("PRIMARY") || item.getOrNull(i).isWord("UNIQUE")) {
                val isPrimary = item[i].isWord("PRIMARY")
                val keyOpen = (i + 1 until item.size).first { item[it].isPunct("(") }
                val key = indexedColumns(splitParenthesized(item, keyOpen).first)
                if (isPrimary) primaryKey(key, false) else addAutoIndex(key)
            }
            continue
        }

        val name = head.text
        var i = 1
        val typeWords = ArrayList<String>()
        while (i < item.size && !(item[i].kind == Kind.WORD && item[i].text.uppercase() in COLUMN_CONSTRAINT_WORDS)) {
            if (item[i].isPunct("(")) {
                // VARCHAR(255), DECIMAL(10, 2)
                var depth = 0
                do {
                    if (item[i].isPunct("(")) {
                        depth++
                    } else if (item[i].isPunct(")")) {
                        depth--
                    }
                    i++
                } while (i < item.size && depth > 0)
                continue
            }
            typeWords.add(item[i].text)
            i++
        }
        var defaultValue: Any? = null
        var primaryDescending: Boolean? = null
        var unique = false
        while (i < item.size) {
            when {
                item[i].isWord("PRIMARY") && item.getOrNull(i + 1).isWord("KEY") ->
                    primaryDescending = item.getOrNull(i + 2).isWord("DESC")
                item[i].isWord("UNIQUE") -> unique = true
                item[i].isWord("DEFAULT") -> defaultValue = literal(item, i + 1)
            }
            i++
        }
        columns.add(SqliteColumn(name, typeWords.joinToString(" "), defaultValue))
        primaryDescending?.let { primaryKey(listOf(SqliteIndexColumn(name, it)), it) }
        if (unique) addAutoIndex(listOf(SqliteIndexColumn(name, false)))
    }
    return ParsedTable(columns, rowidColumn, withoutRowid, autoIndexes)
}

/** Reads the column list of a `CREATE INDEX` statement. */
internal fun parseCreateIndex(sql: String): ParsedIndex {
    val tokens = tokenize(sql)
    val on = tokens.indexOfFirst { it.isWord("ON") }
    val open = if (on < 0) -1 else (on until tokens.size).firstOrNull { tokens[it].isPunct("(") } ?: -1
    if (on < 0 || open < 0) throw SqliteFormatException("not a CREATE INDEX statement")
    val (items, end) = splitParenthesized(tokens, open)
    val partial = tokens.subList(end + 1, tokens.size).any { it.isWord("WHERE") }
    return ParsedIndex(indexedColumns(items), partial)
}
