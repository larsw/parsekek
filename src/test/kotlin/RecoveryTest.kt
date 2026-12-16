package io.github.larsw.parsekek

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import java.math.BigDecimal

class RecoveryTest : FunSpec({

    // statement: digits followed by '.'
    val statement: Parser<Int> = digit.many1().map { it.joinToString("").toInt() } skipR char('.')
    val item = statement.recoverWith(char('.'))

    test("2nd and 4th statements broken give exactly 2 errors with correct indexes") {
        //        0123456789
        val src = "1.a.3.b.5."
        val (values, errors) = runParserRecovering(item, src)
        values shouldBe listOf(1, 3, 5)
        errors.map { it.index } shouldBe listOf(2, 6)
    }

    test("an error after consuming input is reported where it happened") {
        //        0123456789
        val src = "1.2x.3.4 y.5."
        val (values, errors) = runParserRecovering(item, src)
        values shouldBe listOf(1, 3, 5)
        errors.map { it.index } shouldBe listOf(3, 8)
    }

    test("recovery at EOF without a sync point records the error") {
        val (values, errors) = runParserRecovering(item, "1.2")
        values shouldBe listOf(1)
        errors.map { it.index } shouldBe listOf(3)

        val (v2, e2) = runParserRecovering(item, "1.x y z")
        v2 shouldBe listOf(1)
        e2.map { it.index } shouldBe listOf(2)
    }

    test("empty and garbage input terminate") {
        runParserRecovering(item, "") shouldBe (emptyList<Int>() to emptyList())
        val (v, e) = runParserRecovering(item, "!!!???")
        v shouldBe emptyList()
        e shouldHaveSize 1
        val (v2, e2) = runParserRecovering(item, "....")
        v2 shouldBe emptyList()
        e2 shouldHaveSize 4
    }

    test("recoverWith always consumes, so many() terminates") {
        val r = item.many().parse(Input("a.b.c"))
        (r as ParseResult.Ok).value shouldHaveSize 3
        r.next.isEof shouldBe true
        // A zero-width sync cannot cause a loop either
        val p = statement.recoverWith(pure<Char, Unit>(Unit)).many().parse(Input("xyz"))
        (p as ParseResult.Ok).next.isEof shouldBe true
    }

    test("a parser that does not recover stops the run with its error") {
        val (values, errors) = runParserRecovering(statement.map { Recovered.Ok(it) }, "1.2x.3.")
        values shouldBe listOf(1)
        errors.map { it.index } shouldBe listOf(3)
    }

    test("token parsers: error indexes are character offsets of the offending token") {
        val tokens = (tokenize(symbols = setOf(".", "=")) skipR eof).let {
            (runParser(it, "a = 1. b = = . c = 3. d 4. e = 5.") as arrow.core.Either.Right).value
        }
        val stmt: TokenParser<Pair<String, BigDecimal>> =
            (Tokens.identifier skipR Tokens.symbol("=")).then(Tokens.number).skipR(Tokens.symbol("."))
        val (values, errors) = runParserRecovering(stmt.recoverWith(Tokens.symbol(".")), tokens)
        values.map { it.first } shouldBe listOf("a", "c", "e")
        errors shouldHaveSize 2
        errors.map { it.index } shouldBe listOf(11, 24)
    }
})
