package com.whiteboard2.calc

internal object WolframBuiltins {
    /**
     * Names Woxi 0.5.0 implements and protects, so a cell can never define them. Taken from the rows marked as
     * implemented in Woxi's `functions.csv` whose `Attributes` contain `Protected`.
     */
    val NAMES: Set<String> by lazy { PROTECTED.split(Regex("\\s+")).filterTo(HashSet()) { it.isNotEmpty() } }

    private const val PROTECTED = """
        AASTriangle ARIMAProcess ARMAProcess
        ARProcess ASATriangle AbelianGroup Abort AbortProtect Above Abs AbsArg AbsArgPlot AbsoluteCorrelation
        AbsoluteCorrelationFunction AbsoluteDashing AbsoluteFileName AbsolutePointSize AbsoluteThickness AbsoluteTime
        AbsoluteTiming AccountingForm Accumulate Accuracy AccuracyGoal ActionMenu Activate AcyclicGraphQ AddSides AddTo
        AdjacencyGraph AdjacencyList AdjacencyMatrix Adjugate AdjustmentBox AffineTransform AiryAi AiryAiPrime
        AiryAiZero AiryBi AiryBiPrime AiryBiZero AlgebraicIntegerQ AlgebraicNumber AlgebraicNumberDenominator
        AlgebraicNumberNorm AlgebraicNumberTrace AlgebraicUnitQ Alignment All AllMatch AllSameBy AllTrue AllowedHeads
        AlphaChannel Alphabet AlphabeticOrder AlphabeticSort AlternatingFactorial AlternatingGroup
        AlternatingHarmonicNumber Alternatives And AndersonDarlingTest AngerJ AngleBisector AnglePath AnglePath3D
        AngleVector AngularGauge Animate AnimationRepetitions AnimationRunning Animator Annotation AnnotationDelete
        AnnotationKeys AnnotationValue Annuity AnnuityDue Annulus Antialiasing AntihermitianMatrixQ Antisymmetric
        AntisymmetricMatrixQ AnyMatch AnyOrder AnyTrue Apart ApartSquareFree Appearance AppearanceElements AppellF1
        AppellF2 AppellF3 AppellF4 Append AppendTo Apply ApplySides ApplyTo ArcCos ArcCosDegrees ArcCosh ArcCot
        ArcCotDegrees ArcCoth ArcCsc ArcCscDegrees ArcCsch ArcCurvature ArcLength ArcSec ArcSecDegrees ArcSech ArcSin
        ArcSinDegrees ArcSinDistribution ArcSinh ArcTan ArcTanDegrees ArcTanh Area Arg ArgMax ArgMin
        ArithmeticGeometricMean Around Array ArrayComponents ArrayDepth ArrayDot ArrayFilter ArrayFlatten ArrayMesh
        ArrayPad ArrayPlot ArrayQ ArrayReduce ArrayResample ArrayReshape ArrayRules Arrow Arrowheads AspectRatio
        AssessmentFunction AssessmentResultObject AssociateTo Association AssociationMap AssociationQ AssociationThread
        Assuming Assumptions AstronomicalData Asymptotic AsymptoticEqual AsymptoticEquivalent AsymptoticGreater
        AsymptoticGreaterEqual AsymptoticIntegrate AsymptoticLess AsymptoticLessEqual AsymptoticSolve Atom AtomCount
        AtomList AtomQ Attributes Audio AudioAmplify AudioCapture AudioChannels AudioData AudioIntervals AudioJoin
        AudioLength AudioLocalMeasurements AudioMeasurements AudioNormalize AudioPad AudioPitchShift AudioPlot AudioQ
        AudioReverse AudioSampleRate AudioTrim AudioType AugmentedSymmetricPolynomial Automatic AutorunSequencing Axes
        AxesEdge AxesLabel AxesOrigin AxesStyle Axis AxisObject BSplineBasis BSplineCurve BSplineFunction BSplineSurface
        Background Ball Band BandpassFilter BandstopFilter BarChart BarChart3D BarLegend BarabasiAlbertGraphDistribution
        BarnesG BartlettHannWindow BartlettWindow BaseDecode BaseEncode BaseForm BaseStyle Baseline BaselinePosition
        BatesDistribution BattleLemarieWavelet BeckmannDistribution Beep Before Begin BeginPackage BellB BellY Below
        BenfordDistribution BeniniDistribution BenktanderGibratDistribution BenktanderWeibullDistribution BernoulliB
        BernoulliDistribution BernoulliGraphDistribution BernoulliProcess BernsteinBasis BesselI BesselJ BesselJZero
        BesselK BesselY BesselYZero Beta BetaBinomialDistribution BetaDistribution BetaNegativeBinomialDistribution
        BetaPrimeDistribution BetaRegularized Between BetweennessCentrality BezierCurve BezierFunction BinCounts
        BinLists Binarize BinaryDeserialize BinaryDistance BinaryImageQ BinaryRead BinaryReadList BinarySerialize
        BinaryWrite Binomial BinomialDistribution BinomialProcess BinormalDistribution BiorthogonalSplineWavelet
        BipartiteGraphQ BitAnd BitClear BitFlip BitGet BitLength BitNot BitOr BitSet BitShiftLeft BitShiftRight BitXor
        BiweightMidvariance Black BlackmanHarrisWindow BlackmanNuttallWindow BlackmanWindow Blank BlankNullSequence
        BlankSequence Blend Block BlockDiagonalMatrix BlockMap BlockRandom BlomqvistBeta Blue Blur BodePlot BohmanWindow
        Bold Bond BondCount BondList BondQ Bookmarks Boole BooleanConvert BooleanCountingFunction BooleanFunction
        BooleanMaxterms BooleanMinimize BooleanMinterms BooleanQ BooleanRegion BooleanTable BooleanVariables Booleans
        BorelTannerDistribution Bottom BoundaryDiscretizeRegion BoundaryMeshRegion BoundaryMeshRegionQ BoundaryStyle
        BoundingRegion BoxData BoxMatrix BoxRatios BoxStyle BoxWhiskerChart Boxed BrayCurtisDistance Break Brown
        BrownianBridgeProcess BubbleChart BubbleChart3D BubbleHistogram BulletGauge ButterflyGraph
        ButterworthFilterModel Button ButtonBar ButtonBox Byte ByteArray ByteArrayToString ByteCount C CDF CDFWavelet
        CForm CMYKColor CalendarConvert Callout CanberraDistance Cancel CandlestickChart CanonicalGraph CanonicalName
        CantorMesh CantorStaircase CapForm Capitalize CapsuleShape CaputoD CardinalBSplineBasis CarlsonRC CarlsonRD
        CarlsonRE CarlsonRF CarlsonRG CarlsonRJ CarmichaelLambda Cases Cashflow Catalan CatalanNumber Catch
        CategoricalDistribution Catenate CauchyDistribution CauchyMatrix CauchyWindow CayleyGraph Ceiling Cell
        CellBaseline CellGroupData Cells CellularAutomaton CensoredDistribution Center CenterArray CenteredInterval
        CentralFeature CentralMoment CentralMomentGeneratingFunction Cepstrogram ChampernowneNumber Character
        CharacterCounts CharacterName CharacterNormalize CharacterRange CharacteristicFunction CharacteristicPolynomial
        Characters ChartElementData ChartElementFunction ChartElements ChartLabels ChartLayout ChartLegends ChartStyle
        ChebyshevT ChebyshevU Check CheckAbort Checkbox CheckboxBar ChemicalData ChessboardDistance ChiDistribution
        ChiSquareDistribution ChineseRemainder CholeskyDecomposition Chop ChromaticPolynomial Circle CirclePoints
        CircleThrough CirculantGraph CircularArcThrough CircumscribedBall Circumsphere CityData ClassifierFunction
        ClassifierMeasurements ClassifierMeasurementsObject Classify Clear ClearAll ClearAttributes ClearSystemCache
        ClebschGordan ClickPane Clip ClippingStyle Clock ClockGauge Close ClosenessCentrality Closing CloudExport
        ClusteringComponents Coefficient CoefficientArrays CoefficientList CoefficientRules CoifletWavelet Collect
        CollinearPoints ColorBalance ColorCombine ColorConvert ColorData ColorDataFunction ColorDistance ColorFunction
        ColorFunctionScaling ColorNegate ColorProfileData ColorQ ColorReplace ColorRules ColorSeparate ColorSetter
        ColorSlider ColorSpace Colorize Column ColumnAlignments ColumnForm ColumnSpacings Comap ComapApply Commonest
        CommonestFilter CommunityGraphPlot CompanionMatrix CompatibleUnitQ CompilationOptions CompilationTarget Compile
        CompiledFunction Complement CompleteGraph CompleteGraphQ CompleteKaryTree Complex ComplexContourPlot
        ComplexExpand ComplexInfinity ComplexListPlot ComplexPlot ComplexPlot3D ComplexRegionPlot Complexes
        ComplexityFunction ComponentMeasurements ComposeList ComposeSeries CompositeQ Composition CompoundExpression
        CompoundPoissonDistribution Compress CompressedData Condition ConditionalExpression Conditioned Cone Confirm
        ConfirmAssert ConfirmBy ConfirmMatch ConfirmQuiet ConicHullRegion Conjugate ConjugateTranspose Conjunction
        ConnectedComponents ConnectedGraphComponents ConnectedGraphQ ConnectedMeshComponents ConnectedMoleculeComponents
        ConnectedMoleculeQ ConnesWindow Constant ConstantArray ConstantImage Constants Construct ContainsAll ContainsAny
        ContainsExactly ContainsNone ContainsOnly Context Contexts Continue ContinuedFraction ContinuedFractionK
        ContinuousAction ContinuousWaveletData ContinuousWaveletTransform ContourLabels ContourPlot ContourPlot3D
        ContourShading ContourStyle Contours ContraharmonicMean Control ControlActive ControlPlacement ControlType
        ControllabilityMatrix ControllerManipulate Convergents ConvexHullMesh ConvexPolygonQ ConvexPolyhedronQ Convolve
        CoordinateBoundingBox CoordinateBoundingBoxArray CoordinateBounds CoordinateBoundsArray CoordinateTransform
        CoordinateTransformData CoplanarPoints CoprimeQ CopyFile Correlation CorrelationDistance CorrelationFunction Cos
        CosDegrees CosIntegral Cosh CoshIntegral CosineDistance CosineWindow Cot CotDegrees Coth CoulombF CoulombG
        CoulombH1 CoulombH2 Count CountDistinct CountDistinctBy CountRoots CountryData Counts CountsBy Covariance
        CovarianceFunction CoxianDistribution CramerVonMisesTest CreateDirectory CreateUUID CriterionFunction Cross
        CrossMatrix CrossingDetect Csc CscDegrees Csch Cube CubeRoot Cubics Cuboid Cumulant CumulantGeneratingFunction
        Curl CurrentValue Curry CurryApplied Cyan CycleGraph CycleIndexPolynomial Cycles CyclicGroup Cyclotomic Cylinder
        CylindricalDecomposition D DGaussianWavelet DMSList DMSString DSolve DSolveValue DagumDistribution
        DamerauLevenshteinDistance Darker Dashed Dashing DataDistribution DataRange DataReversed Dataset Date DateBounds
        DateDifference DateInterval DateList DateListLogPlot DateListPlot DateObject DateObjectQ DateOverlapsQ
        DatePattern DatePlus DateRange DateSelect DateString DateValue DateWithinQ Dated DatedUnit DaubechiesWavelet
        DavisDistribution DawsonF DayCount DayMatchQ DayName DayPlus DayRange DayRound DaylightQ DeBruijnGraph
        DeBruijnSequence Decapitalize DecimalForm Decompose Decrement DedekindEta Default DefaultLabelStyle
        DefaultValues Defer Definition Degree DegreeCentrality DegreeGraphDistribution DelaunayMesh Delete
        DeleteAdjacentDuplicates DeleteCases DeleteContents DeleteDirectory DeleteDuplicates DeleteDuplicatesBy
        DeleteElements DeleteFile DeleteMissing DeleteObject DeleteSmallComponents DeleteStopwords DelimitedSequence
        Delimiter Delimiters Dendrogram Denominator DensityHistogram DensityPlot DensityPlot3D Deploy Depth DesignMatrix
        Det Diagonal DiagonalMatrix DiagonalMatrixQ DiagonalizableMatrixQ DiamondMatrix DiceDissimilarity
        DictionaryLookup DictionaryWordQ DifferenceDelta DifferenceQuotient DifferenceRoot Differences DiffusionPDETerm
        DigitBlock DigitCharacter DigitCount DigitQ DigitSum DihedralAngle DihedralGroup Dilation Dimensions DiracComb
        DiracDelta DirectedEdge DirectedEdges DirectedGraph DirectedGraphQ DirectedInfinity Direction Directive
        Directory DirectoryName DirectoryQ DirichletBeta DirichletCharacter DirichletCondition DirichletConvolve
        DirichletDistribution DirichletEta DirichletL DirichletLambda DirichletWindow Discard DiscreteAsymptotic
        DiscreteConvolve DiscreteDelta DiscreteHadamardTransform DiscreteHilbertTransform DiscreteIndicator
        DiscreteLimit DiscreteLyapunovSolve DiscreteMarkovProcess DiscretePlot DiscretePlot3D DiscreteRatio
        DiscreteShift DiscreteUniformDistribution DiscreteVariables DiscreteWaveletData DiscreteWaveletPacketTransform
        DiscreteWaveletTransform DiscretizeGraphics DiscretizeRegion Discriminant DisjointQ Disjunction Disk DiskMatrix
        DiskSegment Dispatch DisplayForm DisplayFunction DistanceFunction DistanceMatrix DistanceTransform Distribute
        Distributed DistributionChart DistributionFitTest DistributionParameterAssumptions DistributionParameterQ Div
        Divide DivideBy DivideSides Dividers Divisible DivisorSigma DivisorSum Divisors Do Dodecahedron DominantColors
        Dot DotDashed Dotted DownValues Downsample DrazinInverse Drop DropShadowing Dt DualLinearProgramming DumpSave
        DuplicateFreeQ Duration Dynamic DynamicModule DynamicModuleBox DynamicWrapper E EccentricityCentrality Echo
        EchoFunction EchoLabel EdgeAdd EdgeBetweennessCentrality EdgeConnectivity EdgeContract EdgeCount EdgeDelete
        EdgeDetect EdgeForm EdgeIndex EdgeList EdgeQ EdgeRenderingFunction EdgeRules EdgeShapeFunction EdgeStyle
        EdgeTaggedGraph EdgeTaggedGraphQ EdgeTags EdgeWeightedGraphQ EditDistance Editable EffectiveInterest Eigensystem
        Eigenvalues EigenvectorCentrality Eigenvectors Element ElementData Eliminate Ellipsoid EllipticE EllipticExp
        EllipticF EllipticK EllipticLog EllipticNomeQ EllipticPi EllipticTheta EllipticThetaPrime EmitSound
        EmpiricalDistribution EmptyGraphQ EmptyRegion Enabled Enclose End EndOfFile EndOfLine EndOfString EndPackage
        EngineeringForm Entity EntityClass EntityClassList EntityInstance EntityList EntityProperties EntityProperty
        EntityRegister EntityStore EntityStores EntityUnregister EntityValue Entropy Environment Epilog Equal EqualTo
        Equivalent Erf Erfc Erfi ErlangB ErlangC ErlangDistribution Erosion EstimatedDistribution EuclideanDistance
        EulerAngles EulerE EulerGamma EulerMatrix EulerPhi EulerianGraphQ Evaluate Evaluated EvaluationMonitor
        EvaluationNotebook EvenQ EventData EventHandler EventSeries EventSeriesAccumulate EventSeriesLookup EventSeriesQ
        ExactBlackmanWindow ExactNumberQ ExampleData Except Exception ExceptionQ ExceptionTypeRegisteredQ ExceptionTypes
        ExcludedForms Exclusions ExclusionsStyle Exists Exit Exp ExpGammaDistribution ExpIntegralE ExpIntegralEi
        ExpToTrig Expand ExpandAll ExpandDenominator ExpandFileName ExpandNumerator Expectation Exponent
        ExponentFunction ExponentialDistribution ExponentialGeneratingFunction ExponentialMovingAverage Export
        ExportString Expression ExpressionCell ExpressionGraph ExpressionTree ExtendedGCD ExtentElementFunction
        ExternalIdentifier Extract ExtremeValueDistribution FRatioDistribution FaceForm FaceGrids FaceGridsStyle Factor
        FactorInteger FactorList FactorSquareFree FactorSquareFreeList FactorTerms FactorTermsList Factorial Factorial2
        FactorialMoment FactorialMomentGeneratingFunction FactorialPower Failure FailureDistribution FailureQ False
        FareySequence Fibonacci Fibonorial File FileBaseName FileByteCount FileDate FileExistsQ FileExtension FileFormat
        FileHash FileNameDepth FileNameDrop FileNameJoin FileNameSplit FileNameTake FileNames FilePrint FileSize
        FileTemplate FileType FilledCurve FilledPolarCurve FilledTorus Filling FillingStyle FillingTransform FilterRules
        FinancialDerivative FindArgMax FindArgMin FindClique FindClusters FindCurvePath FindCycle
        FindDistributionParameters FindDivisions FindEulerianCycle FindFile FindFit FindFundamentalCycles
        FindGeometricTransform FindGraphCommunities FindGraphIsomorphism FindHamiltonianCycle FindHamiltonianPath
        FindIndependentEdgeSet FindIndependentVertexSet FindInstance FindIntegerNullVector FindLinearRecurrence FindList
        FindMaxValue FindMaximum FindMaximumFlow FindMinValue FindMinimum FindMinimumCostFlow FindPath FindPeaks
        FindPermutation FindPostmanTour FindRepeat FindRoot FindSequenceFunction FindShortestCurve FindShortestPath
        FindShortestTour FindSpanningTree FindThreshold FindTransientRepeat FiniteAbelianGroupCount FiniteGroupCount
        First FirstCase FirstPassageTimeDistribution FirstPosition FisherRatioTest FisherZDistribution Fit FittedModel
        FixedPoint FixedPointList Flat FlatTopWindow Flatten FlattenAt FlipView Floor Fold FoldList FoldPair
        FoldPairList FoldWhile FoldWhileList FontColor FontFamily FontSize FontSlant FontWeight For ForAll FormBox
        Format FormatType FormulaLookup FortranForm ForwardBackward Fourier FourierCoefficient FourierCosCoefficient
        FourierCosTransform FourierDCT FourierDCTMatrix FourierDST FourierDSTMatrix FourierMatrix FourierParameters
        FourierSequenceTransform FourierSinCoefficient FourierSinTransform FourierTransform FractionBox FractionalPart
        Frame FrameBox FrameLabel FrameMargins FrameStyle FrameTicks FrameTicksStyle Framed FrechetDistribution FreeQ
        FrenetSerretSystem FresnelC FresnelF FresnelG FresnelS Friday FrobeniusNumber FrobeniusReduce FrobeniusSolve
        FromAbsoluteTime FromCharacterCode FromCoefficientRules FromContinuedFraction FromDMS FromDateString FromDigits
        FromJulianDate FromLetterNumber FromPolarCoordinates FromRomanNumeral FromSphericalCoordinates FromUnixTime Full
        FullDefinition FullForm FullGraphics FullMoon FullSimplify Function FunctionContinuous FunctionDomain
        FunctionExpand FunctionInterpolation FunctionRange GCD GaborFilter GaborMatrix GaborWavelet Gamma
        GammaDistribution GammaRegularized Gather GatherBy GaugeFrameSize GaugeFrameStyle GaussianFilter GaussianMatrix
        GaussianOrthogonalMatrixDistribution GaussianUnitaryMatrixDistribution GaussianWindow GegenbauerC General
        GeneralizedLinearModelFit GenerateConditions GeneratingFunction GeoAntipode GeoBackground GeoBounds GeoCircle
        GeoDestination GeoDirection GeoDisk GeoDistance GeoGraphics GeoGridLines GeoGridPosition GeoHistogram GeoLength
        GeoMarker GeoNearest GeoPath GeoPolygon GeoPosition GeoProjection GeoRegionValuePlot GeoScaleBar GeoStyling
        GeometricBrownianMotionProcess GeometricDistribution GeometricMean GeometricMeanFilter GeometricScene
        GeometricTest GeometricTransformation Get GetEnvironment Glaisher GlobalClusteringCoefficient Glow GoldenAngle
        GoldenRatio GompertzMakehamDistribution GoodmanKruskalGamma Goto Grad GradientFilter Graph Graph3D
        GraphAssortativity GraphCenter GraphComplement GraphData GraphDensity GraphDiameter GraphDifference
        GraphDisjointUnion GraphDistance GraphDistanceMatrix GraphEmbedding GraphHub GraphIntersection GraphLayout
        GraphLinkEfficiency GraphPeriphery GraphPlot GraphPlot3D GraphPower GraphPropertyDistribution GraphQ GraphRadius
        GraphReciprocity GraphUnion Graphics Graphics3D GraphicsArray GraphicsColumn GraphicsComplex GraphicsGrid
        GraphicsGroup GraphicsRow Gray GrayLevel Greater GreaterEqual GreaterEqualThan GreaterThan Green Grid GridBox
        GridGraph GridLines GridLinesStyle GroebnerBasis GroupBy GroupElementPosition GroupElementQ GroupElements
        GroupGenerators GroupMultiplicationTable GroupOrbits GroupOrder GroupStabilizer Groupings Gudermannian
        GumbelDistribution HTTPRequest HTTPResponse HaarWavelet HadamardMatrix HalfLine HalfPlane HalfSpace Haloing
        HamiltonianGraphQ HammingDistance HammingWindow HankelH1 HankelH2 HankelMatrix HannWindow HararyGraph
        HarmonicMean HarmonicNumber Hash HatchFilling Haversine HazardFunction Head HeaderLines Heads HeavisideLambda
        HeavisidePi HeavisideTheta HermiteDecomposition HermiteH Hermitian HermitianMatrixQ HessenbergDecomposition
        HexadecimalCharacter Hexahedron HighlightGraph HighlightImage Highlighted HighpassFilter HilbertCurve
        HilbertMatrix Histogram Histogram3D HistogramDistribution HistogramList HistogramTransform HoeffdingD Hold
        HoldAll HoldAllComplete HoldComplete HoldCompleteForm HoldFirst HoldForm HoldPattern HoldRest HorizontalGauge
        HornerForm HotellingTSquareDistribution HoytDistribution Hue HurwitzLerchPhi HurwitzZeta HyperHarmonicNumber
        HyperbolicDistribution HypercubeGraph HyperexponentialDistribution Hyperfactorial Hypergeometric0F1
        Hypergeometric0F1Regularized Hypergeometric1F1 Hypergeometric1F1Regularized Hypergeometric2F1
        Hypergeometric2F1Regularized HypergeometricDistribution HypergeometricPFQ HypergeometricPFQRegularized
        HypergeometricU Hyperlink Hyperplane HypoexponentialDistribution HypothesisTestData I Icosahedron Identity
        IdentityMatrix If Im Image ImageAdd ImageAdjust ImageApply ImageAspectRatio ImageAssemble ImageChannels
        ImageCollage ImageColorSpace ImageCompose ImageConvolve ImageCorrelate ImageCrop ImageData ImageDeconvolve
        ImageDifference ImageDimensions ImageEffect ImageFilter ImageForwardTransformation ImageHistogram ImageLevels
        ImageLines ImageMargins ImageMarker ImageMeasurements ImageMultiply ImagePad ImagePadding ImagePartition
        ImagePeriodogram ImagePerspectiveTransformation ImageQ ImageReflect ImageResize ImageResolution ImageRotate
        ImageScaled ImageSize ImageSubtract ImageTake ImageTransformation ImageTrim ImageType ImageValue
        ImageValuePositions ImplicitRegion Implies Import ImportString In Inactivate Inactive IncidenceGraph
        IncidenceList IncidenceMatrix IncludeConstantBasis Increment IndefiniteMatrixQ IndependentUnit Indeterminate
        IndexGraph Indexed Inequality InexactNumberQ InfiniteLine InfinitePlane Infinity Infix Information Inherited
        Initialization Inner Inpaint Input InputField InputForm InputStream InputString Insert InsertLinebreaks Inset
        Insphere Integer IntegerDigits IntegerExponent IntegerLength IntegerName IntegerPart IntegerPartitions IntegerQ
        IntegerReverse IntegerString Integers Integrate Interleaving InterpolatingFunction
        InterpolatingFunctionCoordinates InterpolatingFunctionDomain InterpolatingFunctionGrid
        InterpolatingFunctionValuesOnGrid InterpolatingPolynomial Interpolation InterpolationOrder Interpretation
        InterpretationBox Interpreter InterquartileRange Interrupt IntersectingQ Intersection Interval
        IntervalIntersection IntervalMarkers IntervalMarkersStyle IntervalMemberQ IntervalSlider IntervalUnion Inverse
        InverseBetaRegularized InverseCDF InverseChiSquareDistribution InverseContinuousWaveletTransform
        InverseEllipticNomeQ InverseErf InverseErfc InverseFourier InverseFourierCosTransform InverseFourierSinTransform
        InverseFourierTransform InverseFunction InverseGammaDistribution InverseGammaRegularized
        InverseGaussianDistribution InverseGudermannian InverseHaversine InverseJacobiCD InverseJacobiCN InverseJacobiCS
        InverseJacobiDC InverseJacobiDN InverseJacobiDS InverseJacobiNC InverseJacobiND InverseJacobiNS InverseJacobiSC
        InverseJacobiSD InverseJacobiSN InverseLaplaceTransform InverseMellinTransform InversePermutation InverseSeries
        InverseSurvivalFunction InverseWaveletTransform InverseWeierstrassP InverseZTransform Invisible
        IrreduciblePolynomialQ IsomorphicGraphQ IsotopeData Italic Item ItemSize ItemStyle JaccardDissimilarity
        JacobiAmplitude JacobiCD JacobiCN JacobiCS JacobiDC JacobiDN JacobiDS JacobiEpsilon JacobiNC JacobiND JacobiNS
        JacobiP JacobiSC JacobiSD JacobiSN JacobiSymbol JacobiZeta JohnsonDistribution Join JoinAcross JoinForm Joined
        JoinedCurve JordanDecomposition JordanReduce JuliaSetPlot JulianDate KCoreComponents KDistribution
        KaiserBesselWindow KaiserWindow KaryTree KatzCentrality KelvinBei KelvinBer KelvinKei KelvinKer KendallTau
        KendallTauTest KernelMixtureDistribution Key KeyComplement KeyDrop KeyDropFrom KeyExistsQ KeyFreeQ
        KeyIntersection KeyMap KeyMemberQ KeySelect KeySort KeySortBy KeyTake KeyUnion KeyValueMap KeyValuePattern Keys
        Khinchin KirchhoffGraph KirchhoffMatrix KleinInvariantJ KnightTourGraph KnownUnitQ KochCurve
        KolmogorovSmirnovTest KroneckerDelta KroneckerProduct KroneckerSymbol KuiperTest KumaraswamyDistribution
        Kurtosis LABColor LCHColor LCM LDLDecomposition LUDecomposition LUVColor Label LabelStyle Labeled
        LabelingFunction LaguerreL LanczosWindow LandauDistribution LaplaceDistribution LaplaceTransform Laplacian
        LaplacianFilter Large Larger Last Latitude LatitudeLongitude LatticeReduce LaunchKernels LayeredGraphPlot
        LeafCount LeapYearQ LeastSquares Left LegendFunction LegendLabel Legended LegendreP LegendreQ Length LengthWhile
        LerchPhi Less LessEqual LessEqualThan LessThan LetterCharacter LetterCounts LetterNumber LetterQ Level
        LeviCivitaTensor LevyDistribution LexicographicOrder LexicographicSort LiftingFilterData LiftingWaveletTransform
        LightBlue LightBrown LightCyan LightDarkSwitched LightGray LightGreen LightMagenta LightOrange LightPink
        LightPurple LightRed LightYellow Lighter Lighting Likelihood Limit LindleyDistribution Line LineGraph LineIndent
        LineIntegralConvolutionPlot LineLegend LinearFractionalTransform LinearGradientFilling LinearModelFit
        LinearProgramming LinearRecurrence LinearSolve LiouvilleLambda List ListAnimate ListContourPlot
        ListContourPlot3D ListConvolve ListCorrelate ListDeconvolve ListDensityPlot ListDensityPlot3D ListFitPlot
        ListFourierSequenceTransform ListInterpolation ListLinePlot ListLinePlot3D ListLogLinearPlot ListLogLogPlot
        ListLogPlot ListPlay ListPlot ListPlot3D ListPointPlot3D ListPolarPlot ListQ ListSliceContourPlot3D
        ListSliceDensityPlot3D ListStepPlot ListStreamPlot ListSurfacePlot3D ListVectorPlot ListZTransform Listable
        LocalClusteringCoefficient LocationTest Locator LocatorAutoCreate LocatorPane Locked Log Log10 Log2 LogBarnesG
        LogGamma LogGammaDistribution LogIntegral LogLikelihood LogLinearPlot LogLogPlot LogLogisticDistribution
        LogNormalDistribution LogPlot LogSeriesDistribution LogicalExpand LogisticDistribution LogisticSigmoid
        LogitModelFit Longest LongestCommonSequence LongestCommonSequencePositions LongestCommonSubsequence
        LongestCommonSubsequencePositions LongestOrderedSequence Longitude Lookup LoopFreeGraphQ LowerCaseQ
        LowerTriangularMatrix LowerTriangularMatrixQ LowerTriangularize LowpassFilter LucasL LunarEclipse LyapunovSolve
        MAProcess MachineNumberQ MachinePrecision Magenta Magnification Magnify Majority MandelbrotSetIterationCount
        MandelbrotSetMemberQ MangoldtLambda ManhattanDistance Manipulate Manipulator MannWhitneyTest MantissaExponent
        Map MapAll MapApply MapAt MapIndexed MapThread MarchenkoPasturDistribution MarcumQ Masking MatchQ
        MatchingDissimilarity MathMLForm MathieuC MathieuCPrime MathieuCharacteristicA MathieuCharacteristicB
        MathieuCharacteristicExponent MathieuGroupM11 MathieuGroupM12 MathieuGroupM22 MathieuGroupM23 MathieuGroupM24
        MathieuS MathieuSPrime Matrices MatrixExp MatrixForm MatrixFunction MatrixLog MatrixMinimalPolynomial MatrixPlot
        MatrixPower MatrixPropertyDistribution MatrixQ MatrixRank Max MaxDate MaxDetect MaxFilter MaxIterations MaxLimit
        MaxMemoryUsed MaxPlotPoints MaxRecursion MaxStableDistribution MaxStepSize MaxSteps MaxValue MaximalBy Maximize
        MaxwellDistribution Mean MeanAround MeanClusteringCoefficient MeanDegreeConnectivity MeanDeviation MeanFilter
        MeanGraphDistance MeanNeighborDegree Median MedianDeviation MedianFilter Medium MeijerG MeixnerDistribution
        MellinTransform MemberQ MemoryAvailable MemoryConstrained MemoryInUse MenuView Merge MersennePrimeExponent
        MersennePrimeExponentQ Mesh MeshCellCount MeshCells MeshCoordinates MeshFunctions MeshPrimitives MeshRegion
        MeshRegionQ MeshShading MeshStyle Message MessageList MessageName Messages Method MexicanHatWavelet MeyerWavelet
        MidDate Midpoint Min MinDate MinDetect MinFilter MinLimit MinMax MinStableDistribution MinValue MinimalBy
        MinimalPolynomial Minimize MinkowskiQuestionMark Minors Minus Missing MissingQ MittagLefflerE MixedFractionParts
        MixedGraphQ MixedMagnitude MixedRadix MixedRadixQuantity MixedUnit MixtureDistribution Mod ModularInverse
        ModularLambda Module Modulus MoebiusMu Molecule MoleculePlot MoleculePlot3D MoleculeQ MoleculeValue Moment
        MomentEvaluate MomentGeneratingFunction MomentOfInertia Monday Monitor MonomialList MoonPhase MoonPhaseDate
        MoonPosition MorletWavelet MorphologicalBinarize MorphologicalComponents MorphologicalEulerNumber
        MorphologicalGraph MorphologicalPerimeter Most MouseAppearance MousePosition Mouseover MovingAverage MovingMap
        MovingMedian MoyalDistribution MultigraphQ Multinomial MultinomialDistribution MultinormalDistribution
        MultipleHarmonicNumber MultiplicativeOrder MultiplySides MultivariateHypergeometricDistribution
        MultivariatePoissonDistribution MultivariateTDistribution MusicChord MusicDuration MusicInterval
        MusicKeySignature MusicMeasure MusicNote MusicObjectQ MusicPitch MusicPlot MusicRest MusicScale MusicScore
        MusicTimeSignature MusicVoice N NArgMax NArgMin NDEigensystem NDEigenvalues NDSolve NDSolveValue NExpectation
        NHoldAll NHoldFirst NHoldRest NIntegrate NMaxValue NMaximize NMinValue NMinimize NProbability NProduct NRoots
        NSolve NSolveValues NSum NakagamiDistribution NameQ Names Nand Nearest NearestFunction NearestNeighborGraph
        NearestTo NeedlemanWunschSimilarity Needs Negative NegativeBinomialDistribution NegativeDefiniteMatrixQ
        NegativeIntegers NegativeMultinomialDistribution NegativeReals NegativeSemidefiniteMatrixQ NeighborhoodGraph
        Nest NestList NestWhile NestWhileList NetEncoder NetGraph NeumannValue NevilleThetaC NevilleThetaD NevilleThetaN
        NevilleThetaS NewMoon NextDate NextPrime NicholsPlot NonCommutativeMultiply NonConstants NonNegative
        NonNegativeIntegers NonNegativeReals NonPositive NoncentralBetaDistribution NoncentralChiSquareDistribution
        NoncentralFRatioDistribution NoncentralStudentTDistribution None NoneTrue NonlinearModelFit Nor NorlundB Norm
        Normal NormalDistribution NormalMatrixQ Normalize NormalizedSquaredEuclideanDistance NormalsFunction Not
        NotElement Notebook NotebookClose NotebookDirectory NotebookGet Nothing Now Null NullSpace Number NumberCompose
        NumberDecompose NumberDigit NumberExpand NumberFieldClassNumber NumberFieldDiscriminant
        NumberFieldFundamentalUnits NumberFieldSignature NumberForm NumberLinePlot NumberMarks NumberPadding NumberPoint
        NumberQ NumberSeparator NumberSigns NumberString Numerator NumeratorDenominator NumericArray NumericQ
        NumericalOrder NumericalSort NuttallWindow NyquistPlot ObservabilityMatrix Octahedron OddQ Off Offset On Once
        OneIdentity Opacity OpenAppend OpenRead OpenWrite Opener OpenerView Opening Operate OperatorApplied OptionValue
        Optional Options OptionsPattern Or Orange Order OrderDistribution OrderedQ Ordering OrderingBy Orderless
        OrderlessPatternSequence OrnsteinUhlenbeckProcess OrthogonalMatrixQ Orthogonalize Out Outer OutputForm
        OutputResponse OutputStream Overflow Overlaps Overlay OverscriptBox OwenT OwnValues PDF PERTDistribution
        PacletDirectoryLoad PacletDirectoryUnload PadLeft PadRight PaddedForm Padding PadeApproximant PageRankCentrality
        PageWidth PairedBarChart PairedHistogram PairedSmoothHistogram PalindromeQ Pane PaneSelector Panel
        ParabolicCylinderD ParallelArray ParallelCases ParallelDo ParallelMap ParallelSelect ParallelTable
        Parallelepiped Parallelize Parallelogram ParameterMixtureDistribution ParametricFunction ParametricNDSolve
        ParametricNDSolveValue ParametricPlot ParametricPlot3D ParametricRegion ParentDirectory ParetoDistribution Part
        PartialCorrelationFunction Partition PartitionsP PartitionsQ ParzenWindow PascalBinomial PascalDistribution
        PassEventsUp PathGraph PathGraphQ Pattern PatternSequence PatternTest PaulWavelet PauliMatrix Pause PeakDetect
        PeanoCurve PearsonChiSquareTest PearsonDistribution PercentForm PerfectNumber PerfectNumberQ PerformanceGoal
        Perimeter PeriodicTablePlot Periodogram PeriodogramArray Permanent PermutationCycles PermutationCyclesQ
        PermutationGroup PermutationLength PermutationList PermutationListQ PermutationMatrix PermutationMax
        PermutationMin PermutationOrder PermutationPower PermutationProduct PermutationReplace PermutationSupport
        Permutations Permute PerpendicularBisector PetersenGraph PfaffianDet Pi Pick PieChart PieChart3D Piecewise
        PiecewiseExpand Pink PixelValue PixelValuePositions Placed Plain PlanarAngle PlanarGraph PlanarGraphQ Play
        PlayRange Plot Plot3D PlotGrid PlotLabel PlotLabels PlotLayout PlotLegends PlotMarkers PlotPoints PlotRange
        PlotRangeClipping PlotRangePadding PlotStyle PlotTheme Plus Pochhammer Point PointLegend PointSize
        PoissonConsulDistribution PoissonDistribution PoissonProcess PoissonWindow PolarAxesOrigin PolarCurve PolarPlot
        PolyGamma PolyLog PolyaAeppliDistribution Polygon PolygonAngle PolygonCoordinates PolygonalNumber
        PolynomialExtendedGCD PolynomialGCD PolynomialLCM PolynomialMod PolynomialQ PolynomialQuotient
        PolynomialQuotientRemainder PolynomialReduce PolynomialRemainder PopupMenu PopupView Position PositionIndex
        PositionLargest PositionSmallest Positive PositiveDefiniteMatrixQ PositiveIntegers PositiveReals
        PositiveSemidefiniteMatrixQ PossibleZeroQ Postfix Power PowerDistribution PowerExpand PowerMod PowerModList
        PowerRange PowerSymmetricPolynomial PowersRepresentations PreDecrement PreIncrement Precedence PrecedenceForm
        Precision PrecisionGoal PreemptProtect Prefix Prepend PrependTo PreviousDate PriceGraphDistribution Prime
        PrimeNu PrimeOmega PrimePi PrimePowerQ PrimeQ PrimeZetaP Primes PrimitivePolynomialQ PrimitiveRoot
        PrimitiveRootList PrincipalComponents PrincipalValue Print PrintTemporary PrintableASCIIQ Prism Probability
        ProbabilityDistribution ProbabilityPlot ProbabilityScalePlot ProbitModelFit Product ProductDistribution
        ProductLog ProgressIndicator Projection Prolog PropertyList PropertyValue Protect Protected ProteinData Pruning
        PseudoInverse PunctuationCharacter Purple Put PutAppend Pyramid QBinomial QFactorial QGamma QPochhammer
        QRDecomposition QuadraticIrrationalQ Quantile QuantilePlot Quantity QuantityDistribution QuantityForm
        QuantityMagnitude QuantityQ QuantityUnit QuantityVariable Quartics QuartileDeviation QuartileSkewness Quartiles
        Query QuestionObject Quiet Quit Quotient QuotientRemainder RGBColor RSolve RSolveValue RadialityCentrality
        RadicalBox RadioButton RadioButtonBar RamanujanTau RamanujanTauL RamanujanTauTheta RamanujanTauZ Ramp Random
        RandomChoice RandomColor RandomComplex RandomDate RandomFunction RandomGraph RandomImage RandomInteger
        RandomPermutation RandomPoint RandomPrime RandomReal RandomSample RandomTime RandomVariate Range
        RankDecomposition RankedMax RankedMin Raster Raster3D RasterSize Rasterize Rational Rationalize Rationals Ratios
        RawArray RawBoxes RayleighDistribution Re ReIm ReImPlot Read ReadLine ReadList ReadProtected ReadString Real
        RealAbs RealDigits RealExponent RealSign RealValuedNumberQ RealValuedNumericQ Reals Reap Rectangle
        RectangleChart RectangleChart3D RecurrenceFilter RecurrenceTable Red Reduce Refine ReflectionMatrix
        ReflectionTransform Refresh Region RegionBounds RegionCentroid RegionConvert RegionDifference RegionDimension
        RegionDisjoint RegionDistance RegionEmbeddingDimension RegionEqual RegionFunction RegionIntersection
        RegionMeasure RegionMember RegionMoment RegionNearest RegionPlot RegionPlot3D RegionProduct RegionQ
        RegionSymmetricDifference RegionUnion RegionWithin RegularExpression RegularPolygon RegularlySampledQ
        RelationGraph Release ReleaseHold ReliabilityDistribution ReliefImage ReliefPlot Remove RemoveAlphaChannel
        RemoveDiacritics RenameDirectory RenameFile Repeated RepeatedNull RepeatedTiming Replace ReplaceAll ReplaceAt
        ReplaceList ReplacePart ReplaceRepeated Rescale RescalingTransform ResetDirectory Residue Resolve
        ResourceFunction Rest Resultant Return Reverse ReverseApplied ReverseBiorthogonalSplineWavelet ReverseGraph
        ReverseSort ReverseSortBy RevolutionAxis RevolutionPlot3D RiceDistribution RiemannR RiemannSiegelTheta
        RiemannSiegelZ Riffle Right RightComposition RogersTanimotoDissimilarity RollPitchYawMatrix RomanNumeral Root
        RootApproximant RootLocusPlot RootMeanSquare RootOfUnityQ RootReduce RootSum RootTree Roots Rotate RotateLabel
        RotateLeft RotateRight RotationMatrix RotationTransform Round RoundingRadius Row RowBox RowLines RowReduce
        RowSpacings RudinShapiro Rule RuleDelayed RulePlot Run RunProcess RunThrough RussellRaoDissimilarity
        SARIMAProcess SARMAProcess SASTriangle SSSTriangle SameQ SampleRate SampledSoundFunction SampledSoundList
        SatisfiabilityCount SatisfiabilityInstances SatisfiableQ Saturday Save SaveDefinitions SavitzkyGolayMatrix
        SawtoothWave Scale ScaleDivisions Scaled ScalingMatrix ScalingTransform Scan SchurDecomposition ScientificForm
        ScorerGi ScorerHi ScriptMinSize ScriptSizeMultipliers Sec SecDegrees Sech SectorChart SectorChart3D
        SectorSpacing SeedRandom Select SelectFirst Selectable SelectedNotebook SelectionMove SelfLoopStyle Sequence
        SequenceAlignment SequenceCases SequenceCount SequenceFold SequenceFoldList SequenceHold SequencePosition
        SequenceReplace SequenceSplit Series SeriesCoefficient SeriesData SessionTime Set SetAccuracy SetAlphaChannel
        SetAttributes SetDelayed SetDirectory SetEnvironment SetOptions SetPrecision SetProperty SetStreamPosition
        SetSystemOptions Setter SetterBar Setting Shallow ShannonWavelet Share Sharpen ShearingMatrix ShearingTransform
        ShiftRegisterSequence Short ShortTimeFourier ShortTimeFourierData Shortest ShortestCurveDistance Show
        SiderealTime SierpinskiCurve Sign SignPadding Signature SignedRegionDistance SimpleGraph SimpleGraphQ
        SimplePolygonQ Simplex Simplify Sin SinDegrees SinIntegral Sinc SinghMaddalaDistribution
        SingularValueDecomposition SingularValueList Sinh SinhIntegral SixJSymbol SkellamDistribution Skewness Skip
        SliceContourPlot3D SliceDensityPlot3D SliceDistribution SlideView Slider Slider2D Slot SlotSequence Small
        Smaller SmithDecomposition SmithWatermanSimilarity SmoothDensityHistogram SmoothHistogram SmoothHistogram3D
        SmoothKernelDistribution Snippet SocketConnect SocketListen SocketListener SocketObject SocketOpen
        SocketReadMessage SocketReadyQ SocketWaitAll SocketWaitNext Sockets SokalSneathDissimilarity SolarEclipse
        SolidAngle Solve SolveAlways SolveValues Sort SortBy Sound SoundNote SoundVolume Source SourceConvention Sow
        Spacer Spacings Span SpanFromAbove SpanFromBoth SpanFromLeft SparseArray SparseArrayQ SpatialGraphDistribution
        Speak SpearmanRho Spectrogram Specularity Sphere SphericalBesselJ SphericalBesselY SphericalHankelH1
        SphericalHankelH2 SphericalHarmonicY SphericalPlot3D SphericalRegion SphericalShell Splice SplineClosed
        SplineDegree Split SplitBy Sqrt SqrtBox SquareFreeQ SquareMatrixQ SquareWave SquaredEuclideanDistance SquaresR
        StableDistribution Stack StackedDateListPlot StackedListPlot StadiumShape StandardBlue StandardBrown
        StandardCyan StandardDeviation StandardDeviationFilter StandardForm StandardGray StandardGreen StandardMagenta
        StandardOrange StandardPink StandardPurple StandardRed StandardYellow Standardize StandbyDistribution StarGraph
        StartOfLine StartOfString StateSpaceModel StationaryDistribution StationaryWaveletPacketTransform
        StationaryWaveletTransform StatusArea StepMonitor StieltjesGamma StirlingS1 StirlingS2 StreamColorFunction
        StreamColorFunctionScaling StreamDensityPlot StreamPlot StreamPlot3D StreamPoints StreamPosition StreamScale
        Streams String StringCases StringContainsQ StringCount StringDelete StringDrop StringEndsQ StringExpression
        StringExtract StringForm StringFreeQ StringInsert StringJoin StringLength StringMatchQ StringPadLeft
        StringPadRight StringPart StringPartition StringPosition StringQ StringRepeat StringReplace StringReplaceList
        StringReplacePart StringReverse StringRiffle StringRotateLeft StringRotateRight StringSplit StringStartsQ
        StringTake StringTakeDrop StringTemplate StringToByteArray StringToStream StringTrim StrokeForm StruveH StruveL
        StudentTDistribution Style StyleBox StyleData SubValues Subdivide Subfactorial Subgraph
        SubresultantPolynomialRemainders SubresultantPolynomials Subresultants SubscriptBox Subsequences SubsetCases
        SubsetCount SubsetMap SubsetPosition SubsetQ SubsetReplace Subsets SubstitutionSystem SubsuperscriptBox Subtract
        SubtractFrom SubtractSides Success Sum SumConvergence SunPosition Sunday Sunrise Sunset SuperscriptBox Surd
        SurfaceArea SurvivalFunction SurvivalModel SurvivalModelFit SuzukiDistribution SwatchLegend Switch Symbol
        SymbolName SymletWavelet Symmetric SymmetricDifference SymmetricGroup SymmetricMatrixQ SymmetricPolynomial
        SymmetricReduction Symmetrize SymmetrizedArray SyntaxInformation SyntaxQ SystemColor SystemsModelDelay TabView
        Table TableForm TableHeadings Tabular TagBox TagSet TagSetDelayed TagUnset TaggingRules Take TakeDrop
        TakeLargest TakeLargestBy TakeList TakeSmallest TakeSmallestBy TakeWhile Tally Tan TanDegrees Tanh TargetUnits
        TautologyQ TeXForm TemplateApply TemplateBox TemplateExpression TemplateIf TemplateObject TemplateSequence
        TemplateSlot TemporalData TensorContract TensorDimensions TensorExpand TensorProduct TensorRank TensorSymmetry
        TensorTranspose TensorWedge TernaryListPlot TestID Tetrahedron Text TextCases TextCell TextData TextGrid
        TextRecognize TextSentences TextString TextWords Texture ThemeColor ThermometerGauge Thick Thickness Thin
        Thinning Thread Threaded ThreeJSymbol Threshold Through Throw ThueMorse Thumbnail Thursday Ticks TicksStyle
        TimeConstrained TimeObject TimeRemaining TimeSeries TimeSeriesInsert TimeSeriesMap TimeSeriesResample
        TimeSeriesRescale TimeSeriesShift TimeSeriesThread TimeSeriesWindow TimeUsed TimeValue TimeZoneConvert
        TimeZoneOffset TimelinePlot Times TimesBy Timing Tiny ToBoxes ToCharacterCode ToColor ToContinuousTimeModel
        ToDiscreteTimeModel ToExpression ToFileName ToLowerCase ToPolarCoordinates ToRadicals ToRules
        ToSphericalCoordinates ToString ToTabular ToUpperCase Today ToeplitzMatrix Together Toggler TogglerBar Tomorrow
        Tooltip Top TopologicalSort Torus TorusGraph Total TotalLayer TotalVariationFilter TotalWidth Tr Trace
        TraceDepth TracePrint TraceScan TrackedSymbols TrackingFunction TraditionalForm TransferFunctionModel
        TransferFunctionPoles TransferFunctionZeros TransformationFunction TransformationMatrix TransformedDistribution
        TransformedField TransformedRegion TransitiveClosureGraph TransitiveReductionGraph Translate
        TranslationTransform Transliterate Transpose Tree TreeCases TreeChildren TreeCount TreeData TreeDelete TreeDepth
        TreeExpression TreeExtract TreeFold TreeForm TreeGraph TreeGraphQ TreeInsert TreeLeafCount TreeLeafQ TreeLeaves
        TreeLevel TreeMap TreePlot TreePosition TreeQ TreeReplacePart TreeRules TreeScan TreeSelect TreeSize Triangle
        TriangleCenter TriangleConstruct TriangleMeasurement TriangleWave TriangularDistribution TriangulateMesh
        TrigExpand TrigFactor TrigReduce TrigToExp Trigger TrimmedMean TrimmedVariance True TrueQ TruncatedDistribution
        TsallisQGaussianDistribution Tube Tuesday TukeyLambdaDistribution TukeyWindow Tuples TuranGraph TuringMachine
        TuttePolynomial TwoWayRule URL URLBuild URLDecode URLEncode URLParse URLQueryDecode URLQueryEncode URLRead
        UnateQ Uncompress Undefined Underflow Underlined UnderoverscriptBox UnderscriptBox UndirectedEdge
        UndirectedGraph UndirectedGraphQ UndoTrackedVariables Unequal UnequalTo Unevaluated UniformDistribution
        UniformGraphDistribution UniformSumDistribution Union Unique UniqueElements UnitBox UnitConvert UnitDimensions
        UnitStep UnitSystem UnitTriangle UnitVector UnitaryMatrixQ Unitize UnixTime Unprotect UnsameQ Unset UpSet
        UpSetDelayed UpTo UpValues Update UpperCaseQ UpperTriangularMatrix UpperTriangularMatrixQ UpperTriangularize
        Upsample ValueDimensions ValueQ Values VandermondeMatrix Variables Variance VarianceEquivalenceTest
        VarianceGammaDistribution VectorAngle VectorColorFunction VectorDensityPlot VectorGreater VectorGreaterEqual
        VectorLess VectorLessEqual VectorPlot VectorPlot3D VectorQ VectorStyle Vectors Verbatim VerifySolutions
        VertexAdd VertexColors VertexComponent VertexConnectivity VertexContract VertexCoordinates VertexCount
        VertexDegree VertexDelete VertexEccentricity VertexInComponent VertexInDegree VertexIndex VertexLabeling
        VertexLabels VertexList VertexOutComponent VertexOutDegree VertexQ VertexRenderingFunction VertexReplace
        VertexShape VertexShapeFunction VertexSize VertexStyle VertexWeightedGraphQ VerticalGauge VerticalSlider
        ViewAngle ViewCenter ViewMatrix ViewPoint ViewVector ViewVertical Visible Volume VoronoiMesh WaitAll
        WakebyDistribution WaringYuleDistribution WarpingCorrespondence WarpingDistance WatershedComponents
        WatsonUSquareTest WattsStrogatzGraphDistribution WaveletBestBasis WaveletFilterCoefficients WaveletImagePlot
        WaveletListPlot WaveletMapIndexed WaveletMatrixPlot WaveletPhi WaveletPsi WaveletScalogram WaveletThreshold
        WeakStationarity WeaklyConnectedComponents WeaklyConnectedGraphQ WebAudioSearch WeberE Wednesday
        WeibullDistribution WeierstrassHalfPeriods WeierstrassInvariants WeierstrassP WeierstrassPPrime WeierstrassSigma
        WeierstrassZeta WeightedAdjacencyGraph WeightedAdjacencyMatrix WeightedData WeightedGraphQ Weights WelchWindow
        WheelGraph WhenEvent Which While White WhiteNoiseProcess Whitespace WhitespaceCharacter WhittakerM WhittakerW
        WienerFilter WienerProcess WignerD WikidataData WinsorizedMean WinsorizedVariance WishartMatrixDistribution With
        Word WordBoundary WordCharacter WordCloud WordCount WordCounts WordFrequency WorkingPrecision Write WriteLine
        WriteString Wronskian XMLElement XMLObject XMLTemplate XYZColor Xnor Xor Yellow Yesterday YuleDissimilarity
        ZTest ZTransform ZernikeR ZeroSymmetric ZeroTest Zeta ZetaZero ZipfDistribution
    """
}
