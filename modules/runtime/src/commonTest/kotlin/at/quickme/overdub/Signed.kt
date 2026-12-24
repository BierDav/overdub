package at.quickme.overdub

/** The app of these tests. Its only function is replaced by every update below. */
internal open class TestHost(override val hostId: String = "host") : OverdubHost() {
    override val nFns = 1

    override fun call(id: Int, o: Array<Any?>, p: LongArray, b: Int) = error("not needed")

    override suspend fun callS(id: Int, o: Array<Any?>, p: LongArray, b: Int) = error("not needed")
}

/** Updates that were signed beforehand, because the runtime can only check signatures. */
internal object Signed {
    const val KEY =
        "BIsQtYIFc91dx2YYwiAlAzNm9aXBDQ37Mc8V1CO1GT7mqLfPIa7V9WyGfl0URbpO1pdsT7cQiryUIb3TIQhLVYM="
    const val OTHER_KEY =
        "BGsX0fLhLEJH+Lzm5WOkQPJ3A32BLeszoPShOUXYmMKWT+NC4v4af5uO5+tKfA+eFivOM1drMV7Oy7ZAaDe/UfU="

    /** The number of the update that has no content. */
    const val NOTHING = 6

    /** One function that returns "patched" and replaces function 0 of the app. */
    private const val PAYLOAD =
        "4f5644310804686f737405312e342e3002077061746368656400000200000002000a0a0000e80100" +
            "00080002000000020406000000020d00000000000000000000000000000000000000000000000000" +
            "0000"

    private val signatures =
        listOf(
            "3044022017faf2565c0bc0c097329d1f6be5f53b4f3ea320675b8d4b8d64dbee1f0b35f10220475c" +
                "9a5836c4366d1e6124773326440a74929a58a3e5e4da36bc3e9aa141a98e",
            "304402201a31bbd383aaa620c620f661b32eb84c22b2421d11360312fc520b719a62ab2302206160" +
                "83179496ae2a1b490c11d67fd17085a7bdae3d6bf6cab8ea9598dfc3027f",
            "30450220690c319f421153d335d1d17bf182d2e34928dac45eea8194eb850f3ef86be5be022100c4" +
                "21490f5bd1575157abbc182d22ffe2b05182270e8ae1a388a9b0416111ccb0",
            "304502203193d06016c67b1364617c5264519ff85ba22813a32d012bc5e148ff2a6f0322022100c7" +
                "8e8b4df2b553f97a6b8927e2a92e8274bd0d001f6cc87bb16c9de8205935ec",
            "30440220509dd062bdd91fd80bcfa6b9a7e1dea668fc66956b0bd9b32868c44bb3ee068102203cec" +
                "56bf2b5a0b46e79836f6ac97c3d7d4f1061aea9b0f484348fc052dd879f5",
            "304402207c5f23fecd43a054075633c3246106cdec42f91e66fa383ced04ad81004c376102200465" +
                "939f6586286276bf924e012cc3de4d6f7907861284d67bdc2cc0e68f7552",
        )

    /** The label of update 3 is `1.4.3`. */
    fun payload(number: Int): ByteArray =
        if (number == NOTHING) Overdub.nothing("host")
        else PAYLOAD.replace("312e342e30", "312e342e3$number").hexToByteArray()

    fun update(number: Int): ByteArray =
        SignedUpdate(signatures[number - 1].hexToByteArray(), number.toLong(), payload(number))
            .toByteArray()
}
