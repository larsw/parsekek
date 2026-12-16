package io.github.larsw.parsekek

/** What a word (an identifier-shaped run of characters) becomes; see [TokenizerConfig.classifyWord]. */
enum class WordKind {
    /** A [Token.Identifier] */
    Identifier,

    /** A [Token.Variable] */
    Variable,

    /** A [Token.Keyword] */
    Keyword,
}

/** Which tokens numeric literals become; see [TokenizerConfig.numbers]. Literals are always unsigned. */
enum class NumberMode {
    /**
     * Every literal is a [Token.Number] holding a `BigDecimal`: `1`, `1.5`, `.5`, `2.5e-3`. This
     * is what `tokenize(keywords, symbols)` does.
     */
    Decimal,

    /**
     * Every literal is a [Token.Integer] holding a `BigInteger`. A '.' or 'e' is never part of a
     * literal, so "1.5" is the integer 1, then whatever "." is, then 5.
     */
    Integer,

    /** Literals made of digits only are [Token.Integer]s; those with a fraction or exponent are [Token.Number]s. */
    IntegerOrDecimal,
}

/**
 * A custom token rule for [TokenizerConfig.rules]. Make one with [TokenRule] (a parser plus a
 * function that builds the token from the parsed value and its span) or [customToken].
 */
class TokenRule internal constructor(internal val parser: Parser<(Span) -> Token>)

/**
 * Creates a token rule from a text parser. When [parser] succeeds, [build] makes the token from
 * its value and the span it covered (with line and column). When it fails without consuming
 * input the tokenizer tries its other rules; when it fails after consuming input, tokenizing
 * fails with its error. The parser must consume input when it succeeds.
 *
 * ```
 * // Prolog-style quoted atoms: 'hello world'
 * val quotedAtom = TokenRule(char('\'') skipL noneOf("'").many() skipR char('\'')) { chars, span ->
 *     Token.Identifier(chars.joinToString(""), span)
 * }
 * ```
 */
fun <A> TokenRule(parser: Parser<A>, build: (value: A, span: Span) -> Token): TokenRule =
    TokenRule(parser.map { value -> { span: Span -> build(value, span) } })

/**
 * Creates a token rule that makes a [Token.Custom] of the given [kind] from the text [parser]
 * matches, e.g. `customToken("regex", regexLiteral)`. Parse such tokens with [Tokens.custom].
 */
fun customToken(kind: String, parser: Parser<*>): TokenRule = TokenRule(Parser { inp ->
    when (val r = parser.parse(inp)) {
        is ParseResult.Ok -> {
            val text = inp.textUntil(r.next)
            ParseResult.Ok({ span: Span -> Token.Custom(kind, text, span) }, r.next)
        }
        is ParseResult.Err -> r
    }
})

/**
 * What [tokenize] recognizes. Everything is off by default, so `TokenizerConfig(keywords, symbols)`
 * tokenizes exactly like `tokenize(keywords, symbols)`.
 *
 * At each position the tokenizer first skips whitespace and comments, then tries, in order:
 * 1. the custom [rules], in list order;
 * 2. a string literal, if the character is one of the [stringQuotes];
 * 3. a directive, if the character is the [directivePrefix] and a word follows it;
 * 4. the [keywords], as whole words;
 * 5. a word: an identifier, variable or keyword as [classifyWord] says;
 * 6. a number, as [numbers] says;
 * 7. the longest of the [symbols] that matches.
 *
 * Numbers come before symbols, but a '.' is only part of a number when a digit follows it, so
 * with the symbol ".." the input "1..3" is 1, "..", 3, while "1.5" is one number (in
 * [NumberMode.Decimal] and [NumberMode.IntegerOrDecimal]).
 *
 * Every token's [Span] has the line and column of its start and end, computed in the same pass.
 *
 * An ASP-like configuration:
 * ```
 * val asp = TokenizerConfig(
 *     keywords = setOf("not"),
 *     symbols = setOf(":-", ":~", "..", ".", ",", "(", ")", "[", "]", "@", "<=", "<>", "**", "*", "/", "+", "-"),
 *     classifyWord = TokenizerConfig.variablesByCase,
 *     numbers = NumberMode.Integer,
 *     stringQuotes = setOf('"'),
 *     directivePrefix = '#',
 *     lineComments = listOf("%"),
 *     blockComments = listOf("%*" to "*%"),
 * )
 * val tokens = runOrThrow(tokenize(asp), "p(X) :- q(X), not r(X). #show p/1. % done")
 * ```
 *
 * ## Your own token type
 *
 * When [Token] doesn't fit, add a rule that makes [Token.Custom] tokens (see [customToken]), or
 * use a token type of your own. All combinators work on any `GenericParser<T, A>`, so write a
 * lexer as a `Parser<List<MyToken>>`, match single tokens with [token], and run the result with
 * the [runParser] overload that takes a `spanOf` function:
 * ```
 * sealed interface MyToken { val span: Span }
 * data class Word(val text: String, override val span: Span) : MyToken
 * data class Num(val value: Long, override val span: Span) : MyToken
 *
 * val word: GenericParser<MyToken, String> = token("word") { (it as? Word)?.text }
 * val num: GenericParser<MyToken, Long> = token("number") { (it as? Num)?.value }
 * val pair: GenericParser<MyToken, Pair<String, Long>> = word then num
 *
 * runParser(pair, myLexer(source), spanOf = { it.span })
 * ```
 *
 * @property keywords Words that become [Token.Keyword]s. They only match whole words, so
 *   "iffy" is not the keyword "if".
 * @property symbols Operators and punctuation, matched longest first: with "<" and "<=" the
 *   input "<=" is one symbol.
 * @property classifyWord Decides what a word that isn't one of the [keywords] becomes. The
 *   default makes every word an identifier; [variablesByCase] gives Prolog-style variables.
 * @property isWordStart Characters that can start a word (and a directive name). Defaults to
 *   letters and '_'.
 * @property isWordPart Characters that can continue a word. Defaults to letters, digits and '_'.
 *   Keywords end where the word ends.
 * @property numbers Which tokens numeric literals become.
 * @property stringQuotes Characters that open and close a string literal, e.g. `setOf('"')`. A
 *   string ends at the same quote it started with and may not span lines. The escapes `\n`,
 *   `\t`, `\r`, `\"`, `\'` and `\\` are resolved; any other escape is an error, as is a string
 *   with no closing quote.
 * @property directivePrefix A character that, directly followed by a word, makes a
 *   [Token.Directive] such as `#show`. A directive wins over a line comment with the same
 *   prefix; the prefix followed by anything else is not a directive.
 * @property lineComments Prefixes that start a comment running to the end of the line, e.g. `%`,
 *   `#` or `//`.
 * @property blockComments Open and close delimiters of block comments, e.g. `"/*" to "*/"`.
 *   Block comments don't nest; one without its close delimiter is an error. Comment
 *   delimiters are matched longest first, so with the line comment `%` and the block comment
 *   `%*`, "%*" opens a block comment.
 * @property keepComments If true, comments become [Token.Comment]s in the output instead of
 *   being skipped. Filter them out before parsing, e.g. `tokens.filterNot { it is Token.Comment }`.
 * @property rules Custom token rules, tried before the built-in ones in list order.
 */
data class TokenizerConfig(
    val keywords: Set<String> = emptySet(),
    val symbols: Set<String> = emptySet(),
    val classifyWord: (String) -> WordKind = { WordKind.Identifier },
    val isWordStart: (Char) -> Boolean = ::isIdentifierStart,
    val isWordPart: (Char) -> Boolean = ::isIdentifierPart,
    val numbers: NumberMode = NumberMode.Decimal,
    val stringQuotes: Set<Char> = emptySet(),
    val directivePrefix: Char? = null,
    val lineComments: List<String> = emptyList(),
    val blockComments: List<Pair<String, String>> = emptyList(),
    val keepComments: Boolean = false,
    val rules: List<TokenRule> = emptyList(),
) {
    init {
        require(lineComments.none { it.isEmpty() }) { "line comment prefixes must not be empty" }
        require(blockComments.none { (open, close) -> open.isEmpty() || close.isEmpty() }) {
            "block comment delimiters must not be empty"
        }
    }

    companion object {
        /**
         * Classifies words the way Prolog, Datalog and ASP do: a word starting with an upper
         * case letter or '_' is a variable (`X`, `Person`, `_`, `_tmp`), any other word an
         * identifier.
         */
        val variablesByCase: (String) -> WordKind = { word ->
            val first = word.first()
            if (first.isUpperCase() || first == '_') WordKind.Variable else WordKind.Identifier
        }
    }
}

/**
 * Creates a tokenizer for the entire input, configured by [config]. Fails at the first
 * character that starts no token, on an unterminated string or block comment, and on an
 * invalid escape in a string.
 *
 * @param config What to recognize
 * @return Parser that produces a list of tokens
 */
fun tokenize(config: TokenizerConfig): Parser<List<Token>> {
    val lexer = Lexer(config)
    return Parser { inp -> lexer.run(inp) }
}

// The scanning position, with the line and column of `index` kept up to date as it moves.
private class Cursor(val chars: CharSource, var index: Int, start: Position) {
    private var line = start.line
    private var column = start.column

    val position: Position get() = Position(line, column)

    fun moveTo(end: Int) {
        while (index < end) {
            if (chars.isLineBreakAt(index)) {
                line += 1
                column = 1
            } else {
                column += 1
            }
            index += 1
        }
    }

    /** Moves to [end] and returns the span covered, with positions. */
    fun spanTo(end: Int): Span {
        val start = index
        val startPosition = position
        moveTo(end)
        return Span(start, end, startPosition, position)
    }
}

private sealed interface Scanned
private class Match(val end: Int, val build: (Span) -> Token) : Scanned
private class Failure(val error: ParseError) : Scanned

private class Lexer(private val config: TokenizerConfig) {
    private val keywords = config.keywords.filter { it.isNotEmpty() }
    private val keywordSet = keywords.toHashSet()

    // When every keyword is shaped like a word, a word is a keyword exactly when it is in the
    // set. Otherwise keywords are tried one by one, in set order, before words.
    private val keywordsAreWords = keywords.all(::isWord)

    private val symbolsByFirst: Map<Char, List<String>> =
        config.symbols.filter { it.isNotEmpty() }.sortedByDescending { it.length }.groupBy { it[0] }

    // Longest first, so "%*" opens a block comment before "%" opens a line comment.
    private val commentOpeners: List<Pair<String, String?>> =
        (config.blockComments.map { (open, close) -> open to close } + config.lineComments.map { it to null })
            .sortedByDescending { it.first.length }

    private fun isWord(text: String): Boolean =
        config.isWordStart(text[0]) && text.drop(1).all(config.isWordPart)

    fun run(inp: Input<Char>): ParseResult<Char, List<Token>> {
        val chars = inp.chars
        val cursor = Cursor(chars, inp.index, inp.position())
        val tokens = ArrayList<Token>()
        while (true) {
            skipTrivia(cursor, tokens)?.let { return ParseResult.Err(it, consumed = true) }
            if (!chars.has(cursor.index)) break
            when (val scanned = scanToken(inp.source, chars, cursor.index)) {
                null -> return ParseResult.Err(
                    ParseError(cursor.index, setOf("token", "end of input")),
                    consumed = cursor.index > inp.index
                )
                is Failure -> return ParseResult.Err(scanned.error, consumed = true)
                is Match -> tokens += scanned.build(cursor.spanTo(scanned.end))
            }
        }
        return ParseResult.Ok(tokens, Input(inp.source, cursor.index))
    }

    // Skips whitespace and comments, keeping comments if configured. Returns an error for an
    // unterminated block comment.
    private fun skipTrivia(cursor: Cursor, tokens: MutableList<Token>): ParseError? {
        val chars = cursor.chars
        while (true) {
            var i = cursor.index
            while (chars.has(i) && chars.charAt(i).isWhitespace()) i += 1
            cursor.moveTo(i)
            if (!chars.has(i) || commentOpeners.isEmpty() || isDirectiveAt(chars, i)) return null
            val (open, close) = commentOpeners.firstOrNull { chars.startsWith(i, it.first) } ?: return null
            var end = i + open.length
            if (close == null) {
                while (chars.has(end) && chars.charAt(end) != '\n' && chars.charAt(end) != '\r') end += 1
            } else {
                while (!chars.startsWith(end, close)) {
                    if (!chars.has(end)) {
                        return ParseError(i, setOf("\"${escape(close)}\""), "unterminated block comment")
                    }
                    end += 1
                }
                end += close.length
            }
            val span = cursor.spanTo(end)
            if (config.keepComments) tokens += Token.Comment(chars.slice(i, end), span)
        }
    }

    private fun scanToken(source: Source<Char>, chars: CharSource, i: Int): Scanned? {
        for (rule in config.rules) {
            when (val r = rule.parser.parse(Input(source, i))) {
                is ParseResult.Ok -> {
                    check(r.next.index > i) { "a custom token rule succeeded without consuming input at index $i" }
                    return Match(r.next.index, r.value)
                }
                is ParseResult.Err -> if (r.consumed) return Failure(r.error)
            }
        }
        val c = chars.charAt(i)
        if (c in config.stringQuotes) return scanString(chars, i, c)
        if (isDirectiveAt(chars, i)) {
            val end = wordEnd(chars, i + 2)
            val text = chars.slice(i, end)
            return Match(end) { Token.Directive(text, it) }
        }
        if (!keywordsAreWords) {
            for (kw in keywords) {
                val end = i + kw.length
                if (chars.startsWith(i, kw) && !(chars.has(end) && config.isWordPart(chars.charAt(end)))) {
                    return Match(end) { Token.Keyword(kw, it) }
                }
            }
        }
        if (config.isWordStart(c)) return scanWord(chars, i)
        scanNumberToken(chars, i)?.let { return it }
        val symbol = symbolsByFirst[c]?.firstOrNull { chars.startsWith(i, it) } ?: return null
        return Match(i + symbol.length) { Token.Symbol(symbol, it) }
    }

    private fun isDirectiveAt(chars: CharSource, i: Int): Boolean {
        val prefix = config.directivePrefix ?: return false
        return chars.charAt(i) == prefix && chars.has(i + 1) && config.isWordStart(chars.charAt(i + 1))
    }

    private fun wordEnd(chars: CharSource, from: Int): Int {
        var end = from
        while (chars.has(end) && config.isWordPart(chars.charAt(end))) end += 1
        return end
    }

    private fun scanWord(chars: CharSource, i: Int): Scanned {
        val end = wordEnd(chars, i + 1)
        val word = chars.slice(i, end)
        val kind = if (word in keywordSet) WordKind.Keyword else config.classifyWord(word)
        return when (kind) {
            WordKind.Identifier -> Match(end) { Token.Identifier(word, it) }
            WordKind.Variable -> Match(end) { Token.Variable(word, it) }
            WordKind.Keyword -> Match(end) { Token.Keyword(word, it) }
        }
    }

    private fun scanNumberToken(chars: CharSource, i: Int): Scanned? {
        val decimal = config.numbers != NumberMode.Integer
        val end = scanNumber(chars, i, signed = false, decimal = decimal) ?: return null
        val literal = chars.slice(i, end)
        if (config.numbers == NumberMode.Integer ||
            (config.numbers == NumberMode.IntegerOrDecimal && literal.all { it in '0'..'9' })
        ) {
            val value = literal.toBigInteger()
            return Match(end) { Token.Integer(value, it) }
        }
        val value = literal.toBigDecimalOrNull()
            ?: return Failure(ParseError(i, setOf("number"), "$literal is out of range"))
        return Match(end) { Token.Number(value, it) }
    }

    private fun scanString(chars: CharSource, start: Int, quote: Char): Scanned {
        val value = StringBuilder()
        var i = start + 1
        while (true) {
            if (!chars.has(i) || chars.charAt(i) == '\n' || chars.charAt(i) == '\r') {
                return Failure(
                    ParseError(start, setOf("'${escape(quote.toString())}'"), "unterminated string literal")
                )
            }
            val c = chars.charAt(i)
            when {
                c == quote -> return Match(i + 1) { Token.StringLiteral(value.toString(), it) }
                c == '\\' && chars.has(i + 1) -> {
                    val resolved = when (val e = chars.charAt(i + 1)) {
                        'n' -> '\n'
                        't' -> '\t'
                        'r' -> '\r'
                        '"', '\'', '\\' -> e
                        else -> return Failure(
                            ParseError(i, setOf("escape sequence"), "invalid escape \\${escape(e.toString())}")
                        )
                    }
                    value.append(resolved)
                    i += 2
                }
                else -> {
                    value.append(c)
                    i += 1
                }
            }
        }
    }
}

private fun CharSource.startsWith(index: Int, prefix: String): Boolean {
    for (k in prefix.indices) {
        if (!has(index + k) || charAt(index + k) != prefix[k]) return false
    }
    return true
}
