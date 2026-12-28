package com.whiteboard2.calc

/**
 * Woxi can also read and delete files, start programs and use the network. An expression that an AI agent
 * wrote may only use the functions below. A list of forbidden names would not do: `Symbol["ReadString"]`
 * and `ToExpression` reach every function, and new Woxi versions add more.
 */
private val MATH_NAMES: Set<String> = """
    Pi E I Infinity ComplexInfinity Indeterminate Degree GoldenRatio EulerGamma Catalan True False Null None All Automatic
    Integers Rationals Reals Complexes Primes Booleans Integer Rational Real Complex List Rule RuleDelayed
    Plus Times Subtract Divide Minus Power Sqrt CubeRoot Surd Exp Log Log2 Log10 Abs Sign Mod Quotient QuotientRemainder
    Floor Ceiling Round IntegerPart FractionalPart Max Min Clip Total Mean Median Variance StandardDeviation Commonest Quantile
    Sin Cos Tan Cot Sec Csc ArcSin ArcCos ArcTan ArcCot ArcSec ArcCsc Sinh Cosh Tanh Coth Sech Csch ArcSinh ArcCosh ArcTanh Sinc
    Re Im Conjugate Arg ReIm AbsArg ComplexExpand TrigExpand TrigReduce TrigFactor TrigToExp ExpToTrig
    Integrate NIntegrate D Dt Derivative Limit Sum NSum Product NProduct Series SeriesCoefficient Normal O Residue
    Solve NSolve Reduce Eliminate FindRoot DSolve DSolveValue NDSolve RSolve C Assumptions Method Maximize Minimize NMaximize NMinimize FindMinimum FindMaximum
    Simplify FullSimplify Expand ExpandAll Factor FactorTerms Collect Together Apart Cancel PowerExpand Numerator Denominator
    Coefficient CoefficientList Exponent PolynomialQuotient PolynomialRemainder PolynomialGCD PolynomialLCM Resultant Discriminant Roots Root ToRadicals
    LaplaceTransform InverseLaplaceTransform FourierTransform InverseFourierTransform DiracDelta HeavisideTheta UnitStep Piecewise
    N Rationalize Chop SetPrecision Accuracy Precision MachinePrecision WorkingPrecision PrecisionGoal AccuracyGoal
    Det Inverse Transpose ConjugateTranspose Tr Dot Cross Norm Normalize MatrixPower MatrixExp MatrixRank RowReduce NullSpace LinearSolve
    Eigenvalues Eigenvectors Eigensystem CharacteristicPolynomial IdentityMatrix DiagonalMatrix Diagonal MatrixForm TableForm
    LUDecomposition QRDecomposition SingularValueDecomposition CholeskyDecomposition Orthogonalize Projection KroneckerProduct Outer Inner
    Factorial Binomial Multinomial Gamma Beta Zeta Erf Erfc BesselJ BesselY LegendreP HermiteH ChebyshevT Fibonacci LucasL BernoulliB
    GCD LCM Prime PrimeQ PrimePi NextPrime FactorInteger Divisors DivisorSigma EulerPhi PowerMod ExtendedGCD IntegerDigits FromDigits BaseForm
    Permutations Subsets Tuples Signature Accumulate Differences Range Table Array Length First Last Rest Most Part Take Drop
    Join Append Prepend Reverse Sort SortBy Union Intersection Complement DeleteDuplicates Flatten Partition Count Position Select Map Apply MapIndexed Thread Function
    Fold FoldList Nest NestList FixedPoint If Which Equal Unequal SameQ UnsameQ Less Greater LessEqual GreaterEqual And Or Not Xor Element
    EvenQ OddQ IntegerQ NumberQ NumericQ Positive Negative NonNegative Replace ReplaceAll ReplaceRepeated Set SetDelayed Module With Block Slot Blank Pattern
    PDF CDF Expectation Probability NormalDistribution BinomialDistribution PoissonDistribution ExponentialDistribution UniformDistribution
    Boole KroneckerDelta Curl Div Grad Laplacian VectorAngle EuclideanDistance ArcLength Area Fit FindFit LinearModelFit Interpolation InterpolatingPolynomial
""".split(Regex("\\s+")).filterTo(HashSet()) { it.isNotEmpty() }

private val NAME = Regex("[\\p{L}$][\\p{L}\\p{N}$]*")

/**
 * Why [expression] is not plain math, or null if it is. The names of the user's own variables start with a
 * small letter or are in [ownNames].
 */
fun whyNotMathOnly(expression: String, ownNames: Collection<String> = emptyList()): String? {
    // Text and `\` could hide a name, a backtick reaches into Woxi's own contexts, << and >> use files.
    for (forbidden in listOf("\"", "\\", "`", "<<", ">>", "::", "?")) {
        if (forbidden in expression) return "$forbidden is not allowed here"
    }
    for (match in NAME.findAll(expression)) {
        val name = match.value
        val isBuiltInName = !name.first().isLowerCase()
        if (isBuiltInName && name !in MATH_NAMES && name !in ownNames && name.length > 1) {
            return "the function $name is not allowed here"
        }
    }
    return null
}
