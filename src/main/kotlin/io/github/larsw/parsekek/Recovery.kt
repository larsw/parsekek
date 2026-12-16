package io.github.larsw.parsekek

/**
 * The outcome of a parser wrapped with [recoverWith]: either the value it parsed, or the error
 * it hit before skipping ahead to a synchronisation point. [runParserRecovering] splits a list
 * of these into values and errors.
 *
 * @param A The type of value the wrapped parser produces
 */
sealed interface Recovered<out A> {
    /** The wrapped parser succeeded. */
    data class Ok<out A>(val value: A) : Recovered<A>

    /** The wrapped parser failed with [error]; input up to the synchronisation point was skipped. */
    data class Failed(val error: ParseError) : Recovered<Nothing>
}

/**
 * Makes this parser recover from failure, so that one pass can report several errors. When the
 * parser fails, whether or not it consumed input, input is skipped element by element from
 * the point of the error until [sync] matches, and everything up to and including the
 * match is consumed. The parser then succeeds with [Recovered.Failed] holding the original
 * error. Typical use: `statement.recoverWith(char('.'))`, with `many()` or
 * [runParserRecovering] repeating it.
 *
 * If [sync] never matches, the rest of the input is skipped and the error is still recorded.
 * A recovery always consumes at least one element, so `many()` over it cannot loop. The one
 * exception is a failure at the very end of input: there is nothing to skip, so the failure
 * is passed on unchanged, and `many()` stops there like it does for any non-consuming failure.
 * A [sync] that matches without consuming input counts only if it is past the start of the
 * parser.
 *
 * Works for text parsers and token parsers alike. For a [TokenParser], the recorded error's
 * index is a token index; [runParserRecovering] maps it to a character index.
 *
 * @param sync Parser for the synchronisation point, e.g. a statement terminator
 * @return A parser that succeeds with [Recovered.Ok] or [Recovered.Failed]
 */
fun <T : Any, A> GenericParser<T, A>.recoverWith(sync: GenericParser<T, *>): GenericParser<T, Recovered<A>> =
    GenericParser { inp ->
        when (val r = this.parse(inp)) {
            is ParseResult.Ok -> ParseResult.Ok(Recovered.Ok(r.value), r.next, r.hint)
            is ParseResult.Err -> {
                var at = Input(inp.source, maxOf(inp.index, r.error.index))
                var next: Input<T>? = null
                while (next == null) {
                    val s = sync.parse(at)
                    when {
                        s is ParseResult.Ok && s.next.index > inp.index -> next = s.next
                        at.isEof -> next = at
                        else -> at = at.advance()
                    }
                }
                if (next.index > inp.index) ParseResult.Ok(Recovered.Failed(r.error), next)
                else r
            }
        }
    }

/**
 * Runs [parser], typically a [recoverWith] statement parser, repeatedly over the whole of
 * [input], and returns the values it parsed together with every error it recovered from, in
 * input order. Each error's [ParseError.index] is a character index into [input].
 *
 * Parsing stops at the end of input. If [parser] fails without recovering (for example when it
 * is not wrapped in [recoverWith]), that error is added to the list and parsing stops there;
 * the same happens if it succeeds without consuming input. An empty input yields two empty
 * lists.
 *
 * @param parser Parser for one item; wrap it in [recoverWith] to continue past errors
 * @param input The text to parse
 * @return The parsed values and the errors
 */
fun <A> runParserRecovering(parser: Parser<Recovered<A>>, input: String): Pair<List<A>, List<ParseError>> =
    collectRecovering(parser, Input(input))

/**
 * Like [runParserRecovering] for a token list. Each error's [ParseError.index] is the character
 * index of the start of the offending token, and [ParseError.found] describes that token, as with
 * `runParser(parser, tokens)`.
 *
 * @param parser Parser for one item; wrap it in [recoverWith] to continue past errors
 * @param tokens The tokens to parse, typically the output of [tokenize]
 * @return The parsed values and the errors
 */
fun <A> runParserRecovering(parser: TokenParser<Recovered<A>>, tokens: List<Token>): Pair<List<A>, List<ParseError>> {
    val (values, errors) = collectRecovering(parser, Input(tokens))
    return values to errors.map { e ->
        val token = tokens.getOrNull(e.index)
        val index = token?.span?.start ?: tokens.lastOrNull()?.span?.end ?: 0
        e.copy(index = index, found = token?.describe() ?: "end of input")
    }
}

private fun <T : Any, A> collectRecovering(
    parser: GenericParser<T, Recovered<A>>,
    start: Input<T>
): Pair<List<A>, List<ParseError>> {
    val values = mutableListOf<A>()
    val errors = mutableListOf<ParseError>()
    var inp = start
    while (!inp.isEof) {
        when (val r = parser.parse(inp)) {
            is ParseResult.Ok -> {
                when (val item = r.value) {
                    is Recovered.Ok -> values += item.value
                    is Recovered.Failed -> errors += item.error
                }
                if (r.next.index <= inp.index) {
                    if (r.value is Recovered.Ok) errors += ParseError(inp.index, emptySet(), "parser succeeded without consuming input")
                    break
                }
                inp = r.next
            }
            is ParseResult.Err -> {
                errors += r.error
                break
            }
        }
    }
    return values to errors
}
