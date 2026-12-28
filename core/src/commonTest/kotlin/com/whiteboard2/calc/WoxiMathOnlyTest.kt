package com.whiteboard2.calc

import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class WoxiMathOnlyTest {
    @Test
    fun allowsMath() {
        for (math in listOf(
            "Integrate[x^2, {x, 1, 2}]",
            "DSolve[y'[x] + y''[x] + 2 y[x] == 0, y[x], x]",
            "f[x_] := Sin[x]^2; f[Pi/4]",
            "a = {{1, 2}, {3, 4}}; Det[a] // N",
            "Limit[Sin[x]/x, x -> 0]",
            "Map[#^2 &, {1, 2, 3}]",
            "A.B + 5!",
        )) assertNull(whyNotMathOnly(math), math)
        assertNull(whyNotMathOnly("Mass * 2", ownNames = listOf("Mass")))
    }

    @Test
    fun refusesFilesProgramsAndNetwork() {
        for (attack in listOf(
            "ReadString[a]", "Run[a]", "RunProcess[{a}]", "Get[a]", "<<a", "1 >> a", "Import[a]", "Export[a, 1]",
            "DeleteFile[a]", "FileNames[]", "URLRead[a]", "Environment[a]", "Symbol[a]", "ToExpression[a]", "Names[]",
            "Symbol[\"ReadString\"]", "System`Run[a]", "\\[CapitalR]un[a]", "x = ReadList; x[a]", "Map[Run, {a}]",
            "\$Path", "Integrate[Run[a], x]", "FromCharacterCode[{82}]", "?a", "Rеad[a]", "(*c*)Run[a]",
        )) assertNotNull(whyNotMathOnly(attack), attack)
    }
}
