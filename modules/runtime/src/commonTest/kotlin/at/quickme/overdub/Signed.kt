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
        "BJMHM5JDYi+QsEGY9dJ3ahVVNhHU2uWsMP4sfu5ewOo2idRu6Y7EzCwuMz9ApYX+SPnZmry9T2cp2wY1dnjuSWs="
    const val OTHER_KEY =
        "BGsX0fLhLEJH+Lzm5WOkQPJ3A32BLeszoPShOUXYmMKWT+NC4v4af5uO5+tKfA+eFivOM1drMV7Oy7ZAaDe/UfU="

    /** The number of the update that has no content. */
    const val NOTHING = 6

    /** One function that returns "patched" and replaces function 0 of the app. */
    private const val PAYLOAD =
        "4f5644310c04686f737405312e342e3002077061746368656400000200000002000a0a0000e80100" +
            "0000080002000000020406000000020d000000000000000000000000000000000000000000000000" +
            "0000000000"

    private val signatures =
        listOf(
            "304502203ef807894384a043c6387db4a2421d6a856bb95d5d4e247a1ebc189cfd48b16302210092" +
                "4cb260cf49b8486c5e436f3bb2d6c8f35263a8c642d9b17bcf2b126bebb727",
            "3046022100b8550a1b395b3b6bcc8c3777cc1494844c49678ba5b6ceceda1217449b7cd164022100" +
                "b66e3d1b05232a822596354764881923f726b9616b86ab1577ee5d12209d7694",
            "304502201dac4f3117785233e03d9292fbf0f4ed2b320c8b224c8e2c16787090be7561550221008e" +
                "bbda34a7e13a5a5ce2f0eb902fb10bc3cf243d5922801c3badeeebe85c1fa2",
            "30440220153e61f215846c1ccd9263e5f828719674f31f119287652b8d17231707461fd802200f7b" +
                "eef6f059b13c8743947d5729f2edfbc51e5ca2ab1cdb5388bd1e96a1968c",
            "30450221008e9348c65e5e2673158722d0f8637d5514b37ae345fcbec8dfdd86f60f8e4b96022035" +
                "acaba443098c50be39f52d4a14af4510370080726d4b001a600ca4ccc8f8bc",
            "3045022100d97ba5372d52508343f827398695860d5dfb77753d6a41f19318ef9a2a5284ff022044" +
                "df4d8472cdfc11b90ca68a0334e40f4867d02f9394b97884d619503d3cf167",
        )

    /** The label of update 3 is `1.4.3`. */
    fun payload(number: Int): ByteArray =
        if (number == NOTHING) Overdub.nothing("host")
        else PAYLOAD.replace("312e342e30", "312e342e3$number").hexToByteArray()

    fun update(number: Int): ByteArray =
        SignedUpdate(signatures[number - 1].hexToByteArray(), number.toLong(), payload(number))
            .toByteArray()
}
