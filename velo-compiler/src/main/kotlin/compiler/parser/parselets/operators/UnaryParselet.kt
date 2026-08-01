package compiler.parser.parselets.operators

import compiler.nodes.Node
import compiler.nodes.UnaryNode
import compiler.parser.Precedence
import compiler.parser.parselets.ExpressionParser
import compiler.parser.parselets.PrefixParselet
import compiler.parser.Token

class UnaryParselet : PrefixParselet {
    override fun parse(parser: ExpressionParser, token: Token): Node {
        // The operand binds below the postfix ops so `!d.key(k)` is `!(d.key(k))`
        // and `-p.get()` is `-(p.get())`, but above the binary ones so
        // `-a * b` stays `(-a) * b`.
        val operand = parser.parseExpression(Precedence.UNARY)
        return UnaryNode(token.value as String, operand)
    }
}
