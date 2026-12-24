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
        "BKjGp7XX8C/aA2NHdQBj8mCD6MWgcLGwGHw7DIoKRpXfqb9NP66MafWJ5HzfwmPWrEImVVd5e+VViAeI051EHtg="
    const val OTHER_KEY =
        "BGsX0fLhLEJH+Lzm5WOkQPJ3A32BLeszoPShOUXYmMKWT+NC4v4af5uO5+tKfA+eFivOM1drMV7Oy7ZAaDe/UfU="

    /** The number of the update that has no content. */
    const val NOTHING = 6

    /** One function that returns "patched" and replaces function 0 of the app. */
    private const val PAYLOAD =
        "4f5644310a04686f737405312e342e3002077061746368656400000200000002000a0a0000e80100" +
            "00080002000000020406000000020d00000000000000000000000000000000000000000000000000" +
            "000000"

    private val signatures =
        listOf(
            "304602210082897495bc08d734b1b3eaa24e30440d34b9aca883b58de3e4123e96f5203e42022100" +
                "dfd67c25f3bf58c819efee597cdaad3a2783a91daa6bea4d84a62dbd7b614238",
            "30450220060db333c1fe1bfd013b60f786ee413a8f48c634e67220f5c9e970ffd252a30b022100d8" +
                "3c1b1a8077a6f841e6409fe0140ed30de3e4dd672fae1e274c5fa0639b397e",
            "3046022100bfb1426a35aa401311286d8638a9a89d2931216316cbb35a235e39e737026386022100" +
                "d2086b07a9303c54f95a70d29afed72e0d0a1a1c60d0f2c2d242ee76bef0f9b8",
            "30440220159db96b323e11f3ab2a1b5f9fd7a42e2f05a8d532402eb77210fc6b06d82c20022046ef" +
                "561298a98e0cb285197e8f2d0911dbb66b8306d94326237b309933ca4433",
            "3044022047696402fcfe9f185d039016cce8f976c8898e146edc73dea0ae7f4d76c17df902205693" +
                "2fd740cb1f1725d08e263ca3167aa819de7824db5163e764c5c2072dac3f",
            "304602210096c9ed78e7830ac289d874f6d446d421d91004354308c4d9bf6d8903873a572f022100" +
                "d7b63ab156f582244e33ca8d23bb0f1a558426189160dcdb997e7aeabed83188",
        )

    /** The label of update 3 is `1.4.3`. */
    fun payload(number: Int): ByteArray =
        if (number == NOTHING) Overdub.nothing("host")
        else PAYLOAD.replace("312e342e30", "312e342e3$number").hexToByteArray()

    fun update(number: Int): ByteArray =
        SignedUpdate(signatures[number - 1].hexToByteArray(), number.toLong(), payload(number))
            .toByteArray()
}
