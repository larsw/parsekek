package io.github.larsw.parsekek

import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.StringReader
import java.math.BigDecimal
import java.math.BigInteger

// A compact rendering of tokens, so expectations fit on a line.
private fun show(t: Token): String = when (t) {
    is Token.Identifier -> "id:${t.name}"
    is Token.Variable -> "var:${t.name}"
    is Token.Number -> "num:${t.value.toPlainString()}"
    is Token.Integer -> "int:${t.value}"
    is Token.Keyword -> "kw:${t.text}"
    is Token.Symbol -> "sym:${t.text}"
    is Token.StringLiteral -> "str:${t.value}"
    is Token.Directive -> "dir:${t.text}"
    is Token.Comment -> "comment:${t.text}"
    is Token.Custom -> "${t.kind}:${t.text}"
}

private fun lex(config: TokenizerConfig, source: String): List<String> =
    runOrThrow(tokenize(config), source).map(::show)

private val aspConfig = TokenizerConfig(
    keywords = setOf("not"),
    symbols = setOf(
        ":-", ":~", ":", "..", ".", ",", ";", "(", ")", "[", "]", "{", "}", "@", "|",
        "<=", ">=", "<>", "!=", "<", ">", "=", "**", "*", "/", "+", "-", "\\",
    ),
    classifyWord = TokenizerConfig.variablesByCase,
    numbers = NumberMode.Integer,
    stringQuotes = setOf('"'),
    directivePrefix = '#',
    lineComments = listOf("%"),
    blockComments = listOf("%*" to "*%"),
)

private fun asp(source: String): List<Token> = runOrThrow(tokenize(aspConfig), source)

// A small ASP grammar over tokens: rules, constraints, weak constraints and #show.
private sealed interface Statement
private data class Atom(val predicate: String, val args: List<String>)
private data class Literal(val negated: Boolean, val atom: Atom)
private data class Rule(val head: Atom?, val body: List<Literal>) : Statement
private data class Weak(val body: List<Literal>, val weight: String, val level: String, val terms: List<String>) : Statement
private data class Show(val predicate: String, val arity: Int) : Statement

private val comma = Tokens.symbol(",")
private val term: TokenParser<String> = Tokens.variable or Tokens.identifier or Tokens.integer.map { it.toString() }
private val atom: TokenParser<Atom> = parser {
    val name = Tokens.identifier.bind()
    val args = between(Tokens.symbol("("), Tokens.symbol(")"), sepBy1(term, comma)).optional().bind()
    Atom(name, args ?: emptyList())
}
private val literal: TokenParser<Literal> =
    (Tokens.keyword("not") skipL atom).map { Literal(true, it) } or atom.map { Literal(false, it) }
private val body: TokenParser<List<Literal>> = sepBy1(literal, comma)
private val rule: TokenParser<Statement> = parser {
    val head = atom.optional().bind()
    val tail = (Tokens.symbol(":-") skipL body).optional().bind()
    Tokens.symbol(".").bind()
    Rule(head, tail ?: emptyList())
}
private val weak: TokenParser<Statement> = parser {
    Tokens.symbol(":~").bind()
    val lits = body.bind()
    Tokens.symbol(".").bind()
    Tokens.symbol("[").bind()
    val weight = term.bind()
    Tokens.symbol("@").bind()
    val level = term.bind()
    val terms = (comma skipL sepBy1(term, comma)).optional().bind()
    Tokens.symbol("]").bind()
    Weak(lits, weight, level, terms ?: emptyList())
}
private val show: TokenParser<Statement> = parser {
    Tokens.directive("#show").bind()
    val name = Tokens.identifier.bind()
    Tokens.symbol("/").bind()
    val arity = Tokens.int.bind()
    Tokens.symbol(".").bind()
    Show(name, arity)
}
private val program: TokenParser<List<Statement>> = (weak or show or rule).many()

// A token type of the caller's own, for the GenericParser extensibility path.
private sealed interface MyToken { val span: Span }
private data class Word(val text: String, override val span: Span) : MyToken
private data class Num(val value: Long, override val span: Span) : MyToken

private val myLexer: Parser<List<MyToken>> = run {
    val word = Parser { inp ->
        when (val r = identifier.parse(inp)) {
            is ParseResult.Ok -> ParseResult.Ok(Word(r.value, Span(inp.index, r.next.index)), r.next)
            is ParseResult.Err -> r
        }
    }
    val num = Parser { inp ->
        when (val r = unsignedLong.parse(inp)) {
            is ParseResult.Ok -> ParseResult.Ok(Num(r.value, Span(inp.index, r.next.index)), r.next)
            is ParseResult.Err -> r
        }
    }
    spaces skipL (word.map<Char, Word, MyToken> { it } or num.map { it }).lexeme().many()
}

class TokenizerConfigTest : FunSpec({

    context("compatibility") {
        test("TokenizerConfig(keywords, symbols) tokenizes like tokenize(keywords, symbols)") {
            val keywords = setOf("if", "in", "int")
            val symbols = setOf("+", "++", "=", "==", ".")
            val source = "if iffy in int x == 1.5 ++ .5 + 99999999999999999999"
            runParser(tokenize(TokenizerConfig(keywords, symbols)), source) shouldBe
                runParser(tokenize(keywords, symbols), source)
        }

        test("the default config makes only the original token kinds") {
            lex(TokenizerConfig(symbols = setOf("#", "\"", "%")), "X \"a\" #b % 1") shouldBe
                listOf("id:X", "sym:\"", "id:a", "sym:\"", "sym:#", "id:b", "sym:%", "num:1")
        }

        test("keywords that are not word-shaped keep their old priority") {
            lex(TokenizerConfig(keywords = setOf("1st", "a-b")), "1st a-b 1") shouldBe
                listOf("kw:1st", "kw:a-b", "num:1")
        }

        test("spans compare by start and end only") {
            val located = Span(0, 2, Position(1, 1), Position(1, 3))
            located shouldBe Span(0, 2)
            located.hashCode() shouldBe Span(0, 2).hashCode()
            located.toString() shouldBe "Span(start=0, end=2)"
            located.line shouldBe 1
            located.column shouldBe 1
            Span(0, 2).position shouldBe Position(0, 0)
            located.copy(end = 3).position shouldBe Position(0, 0)
        }
    }

    context("classifying words") {
        test("variablesByCase makes upper case and '_' words variables") {
            lex(aspConfig, "X x Person person _ _tmp Y2 not") shouldBe
                listOf("var:X", "id:x", "var:Person", "id:person", "var:_", "var:_tmp", "var:Y2", "kw:not")
        }

        test("keywords win over the classifier, which only sees other words") {
            val seen = mutableListOf<String>()
            val config = TokenizerConfig(keywords = setOf("Not"), classifyWord = { seen += it; WordKind.Variable })
            lex(config, "Not Note") shouldBe listOf("kw:Not", "var:Note")
            seen shouldBe listOf("Note")
        }

        test("a classifier can make case-insensitive keywords") {
            val sqlKeywords = setOf("select", "from")
            val config = TokenizerConfig(
                classifyWord = { if (it.lowercase() in sqlKeywords) WordKind.Keyword else WordKind.Identifier },
            )
            lex(config, "SELECT name FROM people") shouldBe listOf("kw:SELECT", "id:name", "kw:FROM", "id:people")
        }

        test("word characters are configurable") {
            val prime = TokenizerConfig(isWordPart = { it.isLetterOrDigit() || it == '_' || it == '\'' })
            lex(prime, "x' x''") shouldBe listOf("id:x'", "id:x''")
        }

        test("Tokens.variable and Tokens.identifier tell the kinds apart") {
            val tokens = asp("X y")
            runParser(Tokens.variable then Tokens.identifier, tokens) shouldBeRight ("X" to "y")
            val error = runParser(Tokens.identifier, asp("X")).shouldBeLeft()
            error.expected shouldBe setOf("identifier")
            error.found shouldBe "variable \"X\""
        }
    }

    context("string literals") {
        val strings = TokenizerConfig(stringQuotes = setOf('"', '\''), symbols = setOf(","))

        test("resolve escapes and cover the quotes") {
            val tokens = runOrThrow(tokenize(strings), """"a\nb\t\"c\" \\ \r\'", 'it''s'""")
            tokens[0] shouldBe Token.StringLiteral("a\nb\t\"c\" \\ \r'", Span(0, 21))
            tokens.drop(1).map(::show) shouldBe listOf("sym:,", "str:it", "str:s")
        }

        test("a string ends at the quote it started with") {
            lex(strings, """"it's" 'say "hi"'""") shouldBe listOf("str:it's", "str:say \"hi\"")
        }

        test("the empty string") {
            lex(strings, "\"\"") shouldBe listOf("str:")
        }

        test("an unterminated string is an error at its opening quote") {
            val error = runParser(tokenize(strings), "x , \"abc").shouldBeLeft()
            error.index shouldBe 4
            error.message shouldBe "unterminated string literal"
            error.expected shouldBe setOf("'\"'")
        }

        test("a string may not span lines") {
            val error = runParser(tokenize(strings), "\"abc\ndef\"").shouldBeLeft()
            error.index shouldBe 0
            error.message shouldBe "unterminated string literal"
        }

        test("a backslash at the end of input is unterminated") {
            runParser(tokenize(strings), "\"abc\\").shouldBeLeft().message shouldBe "unterminated string literal"
        }

        test("an unknown escape is an error at the backslash") {
            val error = runParser(tokenize(strings), "\"a\\qb\"").shouldBeLeft()
            error.index shouldBe 2
            error.message shouldBe "invalid escape \\q"
            error.expected shouldBe setOf("escape sequence")
            shouldThrow<ParseException> { runOrThrow(tokenize(strings), "\"a\\qb\"") }.position shouldBe Position(1, 3)
        }

        test("Tokens.string produces the value and describes strings in errors") {
            val tokens = runOrThrow(tokenize(strings), "\"a\\nb\"")
            runParser(Tokens.string, tokens) shouldBeRight "a\nb"
            runParser(Tokens.identifier, tokens).shouldBeLeft().found shouldBe "string \"a\\nb\""
        }
    }

    context("directives") {
        test("a prefix followed by a word is a directive") {
            lex(aspConfig, "#const n = 3. #show p/1. #maximize{X : p(X)}.") shouldBe listOf(
                "dir:#const", "id:n", "sym:=", "int:3", "sym:.",
                "dir:#show", "id:p", "sym:/", "int:1", "sym:.",
                "dir:#maximize", "sym:{", "var:X", "sym::", "id:p", "sym:(", "var:X", "sym:)", "sym:}", "sym:.",
            )
        }

        test("the prefix without a word is not a directive") {
            lex(TokenizerConfig(directivePrefix = '#', symbols = setOf("#")), "# a #1") shouldBe
                listOf("sym:#", "id:a", "sym:#", "num:1")
            runParser(tokenize(TokenizerConfig(directivePrefix = '#')), "# a").shouldBeLeft().index shouldBe 0
        }

        test("a directive wins over a line comment with the same prefix") {
            val config = TokenizerConfig(directivePrefix = '#', lineComments = listOf("#"), symbols = setOf("."))
            lex(config, "#show p. # a comment\n#1 also a comment\nq") shouldBe listOf("dir:#show", "id:p", "sym:.", "id:q")
        }

        test("Tokens.directive matches any directive or a given one") {
            val tokens = asp("#show #const")
            runParser(Tokens.directive.many(), tokens) shouldBeRight listOf("#show", "#const")
            val error = runParser(Tokens.directive("#show") then Tokens.directive("#show"), tokens).shouldBeLeft()
            error.expected shouldBe setOf("\"#show\"")
            error.found shouldBe "\"#const\""
            error.index shouldBe 6
        }
    }

    context("symbols and numbers") {
        test("multi-character symbols sharing a first character match longest first") {
            lex(aspConfig, ":- :~ : .. . <= <> < ** * :-:~") shouldBe listOf(
                "sym::-", "sym::~", "sym::", "sym:..", "sym:.", "sym:<=", "sym:<>", "sym:<", "sym:**", "sym:*",
                "sym::-", "sym::~",
            )
        }

        test("'..' is not the start of a number in any mode") {
            val symbols = setOf("..", ".")
            lex(TokenizerConfig(symbols = symbols), "1..3") shouldBe listOf("num:1", "sym:..", "num:3")
            lex(TokenizerConfig(symbols = symbols, numbers = NumberMode.Integer), "1..3") shouldBe
                listOf("int:1", "sym:..", "int:3")
            lex(TokenizerConfig(symbols = symbols, numbers = NumberMode.IntegerOrDecimal), "1..3 ..5") shouldBe
                listOf("int:1", "sym:..", "int:3", "sym:..", "int:5")
        }

        test("'..' spans are exact") {
            runOrThrow(tokenize(aspConfig), "p(1..3)").map { it.span } shouldBe
                listOf(Span(0, 1), Span(1, 2), Span(2, 3), Span(3, 5), Span(5, 6), Span(6, 7))
        }

        test("decimals still work where they are allowed") {
            val symbols = setOf("..", ".")
            lex(TokenizerConfig(symbols = symbols), "1.5 .5 1. 2.5e3") shouldBe
                listOf("num:1.5", "num:0.5", "num:1", "sym:.", "num:2500")
            lex(TokenizerConfig(symbols = symbols, numbers = NumberMode.IntegerOrDecimal), "1.5 1 2e3") shouldBe
                listOf("num:1.5", "int:1", "num:2000")
            lex(TokenizerConfig(symbols = symbols, numbers = NumberMode.Integer), "1.5") shouldBe
                listOf("int:1", "sym:.", "int:5")
        }

        test("integer literals are exact and never BigDecimal") {
            val tokens = runOrThrow(tokenize(TokenizerConfig(numbers = NumberMode.Integer)), "0 42 123456789012345678901234567890")
            tokens.map { it.shouldBeInstanceOf<Token.Integer>().value } shouldBe
                listOf(BigInteger.ZERO, BigInteger("42"), BigInteger("123456789012345678901234567890"))
        }

        test("a decimal literal too large for BigDecimal is an error, not an exception") {
            val error = runParser(tokenize(), "1e99999999999").shouldBeLeft()
            error.index shouldBe 0
            error.message shouldBe "1e99999999999 is out of range"
        }

        test("Tokens.integer, Tokens.long and Tokens.int read integers") {
            val ints = TokenizerConfig(numbers = NumberMode.Integer)
            val tokens = runOrThrow(tokenize(ints), "7 2147483647 9223372036854775807")
            runParser(Tokens.integer.many(), tokens) shouldBeRight
                listOf(BigInteger("7"), BigInteger("2147483647"), BigInteger("9223372036854775807"))
            runParser(Tokens.long.many(), tokens) shouldBeRight listOf(7L, 2147483647L, 9223372036854775807L)
            runParser(Tokens.int.many(), tokens.take(2)) shouldBeRight listOf(7, 2147483647)
        }

        test("Tokens.long and Tokens.int fail on values that don't fit") {
            val ints = TokenizerConfig(numbers = NumberMode.Integer)
            val tooLong = runParser(Tokens.long, runOrThrow(tokenize(ints), "9223372036854775808")).shouldBeLeft()
            tooLong.message shouldBe "9223372036854775808 is out of range"
            tooLong.found shouldBe "integer 9223372036854775808"
            val source = "1 2147483648"
            val tooBig = runParser(Tokens.int.many(), runOrThrow(tokenize(ints), source)).shouldBeLeft()
            tooBig.index shouldBe 2
            tooBig.message shouldBe "2147483648 is out of range"
        }

        test("Tokens.number reads integers too, and Tokens.integer rejects decimals") {
            val mixed = runOrThrow(tokenize(TokenizerConfig(numbers = NumberMode.IntegerOrDecimal)), "1 2.5")
            runParser(Tokens.number.many(), mixed) shouldBeRight listOf(BigDecimal("1"), BigDecimal("2.5"))
            val error = runParser(Tokens.integer.many(), mixed).shouldBeLeft()
            error.found shouldBe "number 2.5"
            error.expected shouldBe setOf("integer", "end of input")
        }
    }

    context("comments") {
        test("ASP line and block comments are skipped, '%*' before '%'") {
            lex(aspConfig, "a % line\nb %* block\nstill block *% c %*x*%d %") shouldBe
                listOf("id:a", "id:b", "id:c", "id:d")
        }

        test("C-style comments don't hide '/' and '*' symbols") {
            val config = TokenizerConfig(
                symbols = setOf("/", "*"),
                lineComments = listOf("//"),
                blockComments = listOf("/*" to "*/"),
            )
            lex(config, "a / b // c\n/* d\n * e */ f * g/**/h") shouldBe
                listOf("id:a", "sym:/", "id:b", "id:f", "sym:*", "id:g", "id:h")
        }

        test("several line comment prefixes") {
            val config = TokenizerConfig(lineComments = listOf("#", "//", ";"))
            lex(config, "a # x\nb // y\r\nc ; z\rd") shouldBe listOf("id:a", "id:b", "id:c", "id:d")
        }

        test("comments can be kept as tokens") {
            val tokens = runOrThrow(tokenize(aspConfig.copy(keepComments = true)), "a % one\n%* two\n*% b")
            tokens.map(::show) shouldBe listOf("id:a", "comment:% one", "comment:%* two\n*%", "id:b")
            tokens[1].span shouldBe Span(2, 7)
            tokens[2].span.position shouldBe Position(2, 1)
            tokens[2].span.endPosition shouldBe Position(3, 3)
            tokens[3].position shouldBe Position(3, 4)
            runParser(Tokens.identifier, tokens.drop(1)).shouldBeLeft().found shouldBe "comment"
            runParser(Tokens.identifier.many(), tokens.filterNot { it is Token.Comment }) shouldBeRight listOf("a", "b")
        }

        test("an unterminated block comment is an error at its opening") {
            val error = runParser(tokenize(aspConfig), "a. %* no end").shouldBeLeft()
            error.index shouldBe 3
            error.message shouldBe "unterminated block comment"
            error.expected shouldBe setOf("\"*%\"")
        }

        test("empty comment delimiters are rejected") {
            shouldThrow<IllegalArgumentException> { TokenizerConfig(lineComments = listOf("")) }
            shouldThrow<IllegalArgumentException> { TokenizerConfig(blockComments = listOf("/*" to "")) }
        }
    }

    context("line and column") {
        test("every token knows the line and column of both ends") {
            val source = "a\nbb\r\n  c\rd  %* x\ny *% eee"
            val tokens = runOrThrow(tokenize(aspConfig), source)
            tokens.map { show(it) to it.position } shouldBe listOf(
                "id:a" to Position(1, 1),
                "id:bb" to Position(2, 1),
                "id:c" to Position(3, 3),
                "id:d" to Position(4, 1),
                "id:eee" to Position(5, 6),
            )
            tokens[1].span.endPosition shouldBe Position(2, 3)
            tokens.last().span.endPosition shouldBe Position(5, 9)
        }

        test("positions agree with Input.position()") {
            val source = "p(X) :-\r\n  q(X),\n\tnot r(\"s\\n\"). %* c\r *%\r#show p/1.\n:~ a(X). [1@2, X]"
            for (token in runOrThrow(tokenize(aspConfig), source)) {
                token.span.position shouldBe Input(source, token.span.start).position()
                token.span.endPosition shouldBe Input(source, token.span.end).position()
            }
        }

        test("the plain tokenizer has positions too") {
            val tokens = runOrThrow(tokenize(symbols = setOf("+")), "x\n + 1")
            tokens.map { it.position } shouldBe listOf(Position(1, 1), Position(2, 2), Position(2, 4))
        }

        test("tokenizing from the middle of the input counts from the start of the text") {
            val result = tokenize(aspConfig).parse(Input("xx\n  a b", 3))
            val tokens = result.shouldBeInstanceOf<ParseResult.Ok<Char, List<Token>>>().value
            tokens.map { it.span to it.position } shouldBe listOf(Span(5, 6) to Position(2, 3), Span(7, 8) to Position(2, 5))
        }

        test("streamed input gives the same positions") {
            val text = "p(X) :- q(X).\r\n%* c\n*% #show p/1.\n\"s\" X"
            val expected = runOrThrow(tokenize(aspConfig), text).map { Triple(it, it.position, it.span.endPosition) }
            for (chunkSize in listOf(1, 2, 3, 7, 8192)) {
                val result = tokenize(aspConfig).parse(Input(ReaderSource(StringReader(text), chunkSize)))
                result.shouldBeInstanceOf<ParseResult.Ok<Char, List<Token>>>().value
                    .map { Triple(it, it.position, it.span.endPosition) } shouldBe expected
            }
        }

        test("an unexpected character is reported where it is") {
            val error = shouldThrow<ParseException> { runOrThrow(tokenize(aspConfig), "a.\n  b ?") }
            error.position shouldBe Position(2, 5)
            error.error.expected shouldBe setOf("token", "end of input")
        }
    }

    context("custom rules") {
        test("a rule makes tokens of a built-in kind") {
            val quotedAtom = TokenRule(char('\'') skipL noneOf("'").many() skipR char('\'')) { chars, span ->
                Token.Identifier(chars.joinToString(""), span)
            }
            val config = aspConfig.copy(rules = listOf(quotedAtom))
            val tokens = runOrThrow(tokenize(config), "p('hello world')")
            tokens.map(::show) shouldBe listOf("id:p", "sym:(", "id:hello world", "sym:)")
            tokens[2].span shouldBe Span(2, 15)
            tokens[2].position shouldBe Position(1, 3)
        }

        test("rules come before the built-in ones, in list order") {
            val config = TokenizerConfig(
                symbols = setOf("<", "<=", ">"),
                rules = listOf(customToken("iff", string("<=>")), customToken("arrow", string("<=")))
            )
            lex(config, "a <=> b <= c < d") shouldBe
                listOf("id:a", "iff:<=>", "id:b", "arrow:<=", "id:c", "sym:<", "id:d")
        }

        test("a rule that fails without consuming input lets the others try") {
            val regex = customToken("regex", attempt(char('/') skipL noneOf("/ \n").many1() skipR char('/')))
            val config = TokenizerConfig(symbols = setOf("/"), rules = listOf(regex))
            lex(config, "a / b /x+/") shouldBe listOf("id:a", "sym:/", "id:b", "regex:/x+/")
            runParser(Tokens.custom("regex"), runOrThrow(tokenize(config), "/ab/")) shouldBeRight "/ab/"
            runParser(Tokens.custom("regex", "/ab/"), runOrThrow(tokenize(config), "/ab/")) shouldBeRight "/ab/"
            val error = runParser(Tokens.identifier, runOrThrow(tokenize(config), "/ab/")).shouldBeLeft()
            error.found shouldBe "regex \"/ab/\""
        }

        test("a rule that fails after consuming input fails tokenizing") {
            val regex = customToken("regex", char('/') skipL noneOf("/\n").many1() skipR char('/'))
            val error = runParser(tokenize(TokenizerConfig(rules = listOf(regex))), "a /bc").shouldBeLeft()
            error.index shouldBe 5
            error.expected shouldBe setOf("none of [/\\n]", "'/'")
        }

        test("a rule that succeeds without consuming input is a bug") {
            val empty = TokenRule(pure<Char, Unit>(Unit)) { _, span -> Token.Symbol("", span) }
            shouldThrow<IllegalStateException> { runParser(tokenize(TokenizerConfig(rules = listOf(empty))), "a") }
        }

        test("a token type of your own works with GenericParser and the spanOf runner") {
            val word: GenericParser<MyToken, String> = token("word") { (it as? Word)?.text }
            val num: GenericParser<MyToken, Long> = token("number") { (it as? Num)?.value }
            val pairs = (word then num).many()

            runParser(pairs, runOrThrow(myLexer, "a 1 b 2"), spanOf = { it.span }) shouldBeRight
                listOf("a" to 1L, "b" to 2L)

            val source = "a 1 b c"
            val error = runParser(pairs, runOrThrow(myLexer, source), spanOf = { it.span }) {
                if (it is Word) "word ${it.text}" else "number"
            }.shouldBeLeft()
            error.index shouldBe 6
            error.found shouldBe "word c"
            error.expected shouldBe setOf("number")
            error.pretty(source).lines()[0] shouldBe "Parse error at line 1, column 7 (index 6)"

            val atEnd = runParser(pairs, runOrThrow(myLexer, "a 1 b"), spanOf = { it.span }).shouldBeLeft()
            atEnd.index shouldBe 5
            atEnd.found shouldBe "end of input"
        }
    }

    context("ASP") {
        test("a rule, a directive and a comment") {
            asp("p(X) :- q(X), not r(X). #show p/1. % comment").map(::show) shouldBe listOf(
                "id:p", "sym:(", "var:X", "sym:)", "sym::-",
                "id:q", "sym:(", "var:X", "sym:)", "sym:,",
                "kw:not", "id:r", "sym:(", "var:X", "sym:)", "sym:.",
                "dir:#show", "id:p", "sym:/", "int:1", "sym:.",
            )
        }

        test("a weak constraint") {
            asp(":~ a(X). [1@2, X]").map(::show) shouldBe listOf(
                "sym::~", "id:a", "sym:(", "var:X", "sym:)", "sym:.",
                "sym:[", "int:1", "sym:@", "int:2", "sym:,", "var:X", "sym:]",
            )
        }

        test("strings, intervals, comparison and power") {
            asp("n(1..3). s(\"a\\\"b\"). :- n(X), X <> 2, X ** 2 <= 4.").map(::show) shouldBe listOf(
                "id:n", "sym:(", "int:1", "sym:..", "int:3", "sym:)", "sym:.",
                "id:s", "sym:(", "str:a\"b", "sym:)", "sym:.",
                "sym::-", "id:n", "sym:(", "var:X", "sym:)", "sym:,", "var:X", "sym:<>", "int:2", "sym:,",
                "var:X", "sym:**", "int:2", "sym:<=", "int:4", "sym:.",
            )
        }

        test("a program parses with token parsers only") {
            val source = """
                % a small program
                p(X) :- q(X), not r(X).
                q(a). q(b).
                %* weak
                   constraint *%
                :~ p(X). [1@2, X]
                #show p/1.
            """.trimIndent()
            runParser(program, asp(source)) shouldBeRight listOf(
                Rule(Atom("p", listOf("X")), listOf(Literal(false, Atom("q", listOf("X"))), Literal(true, Atom("r", listOf("X"))))),
                Rule(Atom("q", listOf("a")), emptyList()),
                Rule(Atom("q", listOf("b")), emptyList()),
                Weak(listOf(Literal(false, Atom("p", listOf("X")))), "1", "2", listOf("X")),
                Show("p", 1),
            )
        }

        test("errors in a program point at the line and column of the token") {
            val source = "p(X) :- q(X).\nq(a) :- .\n"
            val tokens = asp(source)
            val error = runParser(program, tokens).shouldBeLeft()
            error.index shouldBe 22
            error.found shouldBe "\".\""
            val bad = tokens.first { it.span.start == error.index }
            bad.position shouldBe Position(2, 9)
            error.pretty(source).lines()[0] shouldBe "Parse error at line 2, column 9 (index 22)"
        }
    }
})
