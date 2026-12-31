<<|@Volatile lateinit var token: String
@Volatile var tries = 1>>
fun result(): String { <<return "old"|token = "x"; token += "y"; tries += 2; return token + tries>> }
