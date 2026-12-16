package io.github.larsw.parsekek

import arrow.core.Either
import arrow.core.left
import arrow.core.right
import java.math.BigDecimal
import java.math.BigInteger

/**
 * A half-open range `[start, end)` of character indices in the source.
 *
 * Spans made by [tokenize] also carry the 1-based line and column of both ends, computed while
 * tokenizing, so callers don't need a second pass over the source. [position] and [endPosition]
 * follow from [start] and [end] in a given source, so they are not part of [equals], [hashCode]
 * or [toString]: `Span(0, 2)` equals a tokenizer span covering the same characters. A span made
 * with the two-argument constructor, or by [copy], has the unknown position `Position(0, 0)`.
 */
data class Span(val start: Int, val end: Int) {
    /** The line and column of [start], or `Position(0, 0)` if unknown. */
    var position: Position = UNKNOWN_POSITION
        private set

    /** The line and column of [end] (the first character after the span), or `Position(0, 0)` if unknown. */
    var endPosition: Position = UNKNOWN_POSITION
        private set

    /** Creates a span that knows the line and column of its ends. */
    constructor(start: Int, end: Int, position: Position, endPosition: Position) : this(start, end) {
        this.position = position
        this.endPosition = endPosition
    }

    /** The 1-based line of [start], or 0 if unknown. */
    val line: Int get() = position.line

    /** The 1-based column of [start], or 0 if unknown. */
    val column: Int get() = position.column
}

private val UNKNOWN_POSITION = Position(0, 0)

/**
 * A token produced by [tokenize]. Its [span] covers the token's own text, without the
 * whitespace around it. Parse a list of tokens with a [TokenParser], built from [Tokens] and
 * the usual combinators.
 *
 * The plain `tokenize(keywords, symbols)` only produces [Identifier], [Number], [Keyword] and
 * [Symbol]. The other kinds come from options in [TokenizerConfig].
 */
sealed interface Token {
    /** The source span this token covers */
    val span: Span

    /** The line and column where this token starts; shorthand for `span.position`. */
    val position: Position get() = span.position

    /** Identifier token */
    data class Identifier(val name: String, override val span: Span) : Token

    /**
     * A word that [TokenizerConfig.classifyWord] classified as a variable, e.g. `X` in Prolog,
     * Datalog or ASP.
     */
    data class Variable(val name: String, override val span: Span) : Token

    /** Numeric literal token. Literals are unsigned; a '-' before one is a [Symbol]. */
    data class Number(val value: BigDecimal, override val span: Span) : Token

    /**
     * Integer literal token, made instead of [Number] for literals without a fraction or exponent
     * when [TokenizerConfig.numbers] is [NumberMode.Integer] or [NumberMode.IntegerOrDecimal].
     * Unsigned, like [Number].
     */
    data class Integer(val value: BigInteger, override val span: Span) : Token

    /** Keyword token */
    data class Keyword(val text: String, override val span: Span) : Token

    /** Symbol/operator token */
    data class Symbol(val text: String, override val span: Span) : Token

    /** String literal token. [value] is the text between the quotes with escapes resolved. */
    data class StringLiteral(val value: String, override val span: Span) : Token

    /** Directive token such as `#show`. [text] includes the prefix. */
    data class Directive(val text: String, override val span: Span) : Token

    /**
     * A comment, including its delimiters. Only produced when [TokenizerConfig.keepComments]
     * is set.
     */
    data class Comment(val text: String, override val span: Span) : Token

    /**
     * A token of a kind the library doesn't know, made by a custom [TokenRule]. [kind] says
     * what it is (e.g. "atom" or "regex"), [text] is its source text or another rendering of it.
     */
    data class Custom(val kind: String, val text: String, override val span: Span) : Token
}

/**
 * Creates a tokenizer for the entire input with given keywords and symbols.
 *
 * Keywords take priority over identifiers but only match whole words ("iffy" is an identifier
 * even when "if" is a keyword). Symbols are matched longest first, so with "=" and "==" the
 * input "==" is one symbol. Whitespace between tokens is skipped.
 *
 * This is `tokenize(TokenizerConfig(keywords, symbols))`; see [TokenizerConfig] for variables,
 * strings, directives, comments, integers and custom rules.
 *
 * @param keywords Set of keyword strings to recognize
 * @param symbols Set of symbol strings to recognize
 * @return Parser that produces a list of tokens
 */
fun tokenize(
    keywords: Set<String> = emptySet(),
    symbols: Set<String> = emptySet()
): Parser<List<Token>> = tokenize(TokenizerConfig(keywords = keywords, symbols = symbols))

/**
 * Parsers that match one token each, for building a [TokenParser]. Run it with
 * `runParser(parser, tokens)`.
 *
 * ```
 * val sum: TokenParser<BigDecimal> =
 *     chainl1(Tokens.number, Tokens.symbol("+").map { { a: BigDecimal, b: BigDecimal -> a + b } })
 * ```
 */
object Tokens {
    /** Matches an identifier token and produces its name. */
    val identifier: TokenParser<String> = token("identifier") { (it as? Token.Identifier)?.name }

    /** Matches a variable token and produces its name. */
    val variable: TokenParser<String> = token("variable") { (it as? Token.Variable)?.name }

    /**
     * Matches a number token and produces its value. Also matches an [Token.Integer], so this
     * reads any numeric literal whatever the [NumberMode].
     */
    val number: TokenParser<BigDecimal> = token("number") {
        when (it) {
            is Token.Number -> it.value
            is Token.Integer -> it.value.toBigDecimal()
            else -> null
        }
    }

    /** Matches an integer token and produces its value. */
    val integer: TokenParser<BigInteger> = token("integer") { (it as? Token.Integer)?.value }

    /** Matches an integer token whose value fits in a Long; a larger one is an error. */
    val long: TokenParser<Long> = integerAs { if (it.bitLength() < Long.SIZE_BITS) it.toLong() else null }

    /** Matches an integer token whose value fits in an Int; a larger one is an error. */
    val int: TokenParser<Int> = integerAs { if (it.bitLength() < Int.SIZE_BITS) it.toInt() else null }

    /** Matches a string literal token and produces its value, with escapes resolved. */
    val string: TokenParser<String> = token("string") { (it as? Token.StringLiteral)?.value }

    /** Matches any directive token and produces its text, e.g. "#show". */
    val directive: TokenParser<String> = token("directive") { (it as? Token.Directive)?.text }

    /** Matches the directive [text], including its prefix: `Tokens.directive("#show")`. */
    fun directive(text: String): TokenParser<String> =
        token("\"$text\"") { (it as? Token.Directive)?.text?.takeIf { d -> d == text } }

    /** Matches the keyword [text]. */
    fun keyword(text: String): TokenParser<String> =
        token("\"$text\"") { (it as? Token.Keyword)?.text?.takeIf { kw -> kw == text } }

    /** Matches the symbol [text]. */
    fun symbol(text: String): TokenParser<String> =
        token("\"$text\"") { (it as? Token.Symbol)?.text?.takeIf { sym -> sym == text } }

    /** Matches a [Token.Custom] of the given [kind] and produces its text. */
    fun custom(kind: String): TokenParser<String> =
        token(kind) { (it as? Token.Custom)?.takeIf { c -> c.kind == kind }?.text }

    /** Matches a [Token.Custom] of the given [kind] and [text]. */
    fun custom(kind: String, text: String): TokenParser<String> =
        token("$kind \"$text\"") { (it as? Token.Custom)?.takeIf { c -> c.kind == kind && c.text == text }?.text }

    private fun <N : Any> integerAs(convert: (BigInteger) -> N?): TokenParser<N> = GenericParser { inp ->
        val tok = inp.peek() as? Token.Integer
            ?: return@GenericParser ParseResult.Err(ParseError.expected(inp.index, "integer"), consumed = false)
        val value = convert(tok.value)
            ?: return@GenericParser ParseResult.Err(
                ParseError(inp.index, setOf("integer"), "${tok.value} is out of range"),
                consumed = true
            )
        ParseResult.Ok(value, inp.advance(1))
    }
}

// How a token is shown in error messages; matches the names Tokens uses for expectations.
internal fun Token.describe(): String = when (this) {
    is Token.Identifier -> "identifier \"$name\""
    is Token.Variable -> "variable \"$name\""
    is Token.Number -> "number ${value.toPlainString()}"
    is Token.Integer -> "integer $value"
    is Token.Keyword -> "\"$text\""
    is Token.Symbol -> "\"$text\""
    is Token.StringLiteral -> "string \"${escape(value)}\""
    is Token.Directive -> "\"$text\""
    is Token.Comment -> "comment"
    is Token.Custom -> "$kind \"${escape(text)}\""
}

/**
 * Runs a parser on all of [tokens] of your own token type, the counterpart of
 * `runParser(parser, tokens: List<Token>)` for tokens that aren't a [Token].
 *
 * A failure's [ParseError.index] is turned into a character index with [spanOf] (the start of
 * the offending token, or the end of the last one at end of input), and [ParseError.found]
 * describes the token with [describe], so `error.pretty(source)` points at the right place.
 * See [TokenizerConfig] for how to plug in a token type of your own.
 *
 * @param parser The parser to run
 * @param tokens The tokens to parse
 * @param spanOf Where a token is in the source text
 * @param describe How a token is shown in error messages
 * @return Either containing the parsed value or parse error
 */
fun <T : Any, A> runParser(
    parser: GenericParser<T, A>,
    tokens: List<T>,
    spanOf: (T) -> Span,
    describe: (T) -> String = { it.toString() }
): Either<ParseError, A> =
    when (val r = (parser skipR endOfInput()).parse(Input(tokens))) {
        is ParseResult.Ok  -> r.value.right()
        is ParseResult.Err -> {
            val token = tokens.getOrNull(r.error.index)
            val index = token?.let(spanOf)?.start ?: tokens.lastOrNull()?.let(spanOf)?.end ?: 0
            r.error.copy(index = index, found = token?.let(describe) ?: "end of input").left()
        }
    }
