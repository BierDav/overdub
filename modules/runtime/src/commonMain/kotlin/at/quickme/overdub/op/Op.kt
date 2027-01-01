package at.quickme.overdub.op

/** Opcodes. This file is compiled into both the plugin and the runtime. */
object Op {
    const val NOP = 0
    const val MOVO = 1
    const val MOVP = 2
    const val LDI = 3
    const val LDJ = 4
    const val LDS = 5
    const val NUL = 6
    const val UNT = 7
    const val BOX = 8
    const val UNB = 9
    const val ADD = 10
    const val SUB = 11
    const val MUL = 12
    const val DIV = 13
    const val REM = 14
    const val AND = 15
    const val OR = 16
    const val XOR = 17
    const val SHL = 18
    const val SHR = 19
    const val USHR = 20
    const val NEG = 21
    const val INV = 22
    const val LADD = 23
    const val LSUB = 24
    const val LMUL = 25
    const val LDIV = 26
    const val LREM = 27
    const val LAND = 28
    const val LOR = 29
    const val LXOR = 30
    const val LSHL = 31
    const val LSHR = 32
    const val LUSHR = 33
    const val LNEG = 34
    const val LINV = 35
    const val FADD = 36
    const val FSUB = 37
    const val FMUL = 38
    const val FDIV = 39
    const val FREM = 40
    const val FNEG = 41
    const val DADD = 42
    const val DSUB = 43
    const val DMUL = 44
    const val DDIV = 45
    const val DREM = 46
    const val DNEG = 47
    const val CONV = 48
    const val ADDI = 49
    const val LT = 50
    const val LE = 51
    const val EQ = 52
    const val NE = 53
    const val FLT = 54
    const val FLE = 55
    const val FEQ = 56
    const val DLT = 57
    const val DLE = 58
    const val DEQ = 59
    const val CMPJ = 60
    const val CMPF = 61
    const val CMPD = 62
    const val NOT = 63
    const val EQO = 64
    const val EQR = 65
    const val JMP = 66
    const val JZ = 67
    const val JNZ = 68
    const val JLT = 69
    const val JLE = 70
    const val JEQ = 71
    const val JNE = 72
    const val JNUL = 73
    const val JNN = 74
    const val JEQI = 75
    const val JNEI = 76
    const val JLTI = 77
    const val JGEI = 78
    const val NREF = 79
    const val RGO = 80
    const val RSO = 81
    const val RGP = 82
    const val RSP = 83
    const val CALN = 84
    const val CALI = 85
    const val CALNS = 86
    const val CALIS = 87
    const val CALV = 88
    const val CALVS = 89
    const val CALF = 90
    const val CALFS = 91
    const val CLO = 92
    const val NEW = 93
    const val GFO = 94
    const val GFP = 95
    const val SFO = 96
    const val SFP = 97
    const val GST = 98
    const val SST = 99
    const val ISC = 100
    const val CKC = 101
    const val CCE = 102
    const val ALN = 103
    const val AGO = 104
    const val AGI = 105
    const val AGT = 106
    const val ASO = 107
    const val ASI = 108
    const val AST = 109
    const val NAR = 110
    const val SLEN = 111
    const val SCH = 112
    const val CAT = 113
    const val THR = 114
    const val NPE = 115
    const val RTO = 116
    const val RTP = 117
    const val RTU = 118
    const val GRD = 119
    const val THN = 120
    const val JNLR = 121
    const val ERR = 122
    const val OUT = 123
    const val KCLS = 124
    const val PREF = 125
    const val KCC = 126
    const val CHN = 127

    /** Like LDI, for the flags of a call that hot reload may have to change. */
    const val LDF = 128

    /** Drops the references in a range of registers: the first one, and how many. */
    const val CLR = 129

    // The value of a `@Volatile` property is in a cell: a new one, and reading and writing an
    // object or a number in it.
    const val CEL = 130
    const val CGO = 131
    const val CSO = 132
    const val CGP = 133
    const val CSP = 134
    const val FORMAT = 6

    /**
     * A number of the installed app, such as that of a function, has the place of its module in the
     * bits from here on. The module that starts the app has the place 0.
     */
    const val PART = 24

    /** The bits for the number inside of its module. */
    const val IN_PART = (1 shl PART) - 1

    // What an update says about itself.
    /** It replaces classes of the app. */
    const val REPLACES = 1

    /** It has classes or static values of its own. */
    const val HAS_OWN = 2

    /** The app consists of several modules: at the end is a list of all but the first one. */
    const val HAS_PARTS = 4

    /**
     * It has an enum or another class that can be in the saved state of Android. The last of the
     * texts has a line with a name for all of these: an update with the same name can read what
     * this one has saved. A line for each enum follows, with the number of the value that has all
     * entries, and the name. It is there so that an app without this flag can read the update.
     */
    const val SAVES = 8
}
