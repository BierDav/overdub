package at.quickme.overdub.server

import at.quickme.overdub.console.Repositories
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The repositories to choose from, on more than one page and from more than one account. */
internal class RepositoryTest : TestServer() {
    private fun json(name: String, minute: Int): String {
        val time = Instant.ofEpochSecond(1_800_000_000L + minute * 60L)
        // a star changes only updated_at on GitHub, and Gitea does not know pushed_at
        val times =
            if (name.startsWith("jane/app"))
                """"pushed_at": "$time", "updated_at": "2030-01-01T00:00:00Z""""
            else """"updated_at": "${time.toString().replace("Z", "+00:00")}""""
        return """{"full_name": "$name", "default_branch": "main", "permissions": {"push": true}, $times}"""
    }

    /** Their changes alternate. */
    private fun link(github: Int, gitea: Int) {
        linked = listOf("gitea", "github")
        lists["api.github.com"] = (1..github).map { json("jane/app-$it", 2 * it) }
        lists["git.test"] = (1..gitea).map { json("jane/tool-$it", 2 * it + 1) }
    }

    @Test
    fun `all pages come, and the newest of every account are searched for releases`() = test {
        link(github = 230, gitea = 230)
        released = setOf("jane/app-200", "jane/tool-195", "jane/app-1")
        signIn("jane")
        val all = ask<Repositories>("GET", "/repositories")
        assertEquals(emptyList(), all.problems)
        assertEquals(listOf("jane/app-200", "jane/tool-195"), all.list.take(2).map { it.name })
        assertEquals(listOf("2.0"), all.list.first().releases)
        val expected = (230 downTo 1).flatMap { listOf("jane/tool-$it", "jane/app-$it") }
        assertEquals(
            expected - setOf("jane/app-200", "jane/tool-195"),
            all.list.drop(2).map { it.name },
        )
        val hosts = searched.groupingBy { it.substringBefore(' ') }.eachCount()
        assertEquals(mapOf("api.github.com" to 40, "git.test" to 40), hosts)

        ask<Repositories>("GET", "/repositories")
        assertEquals(80, searched.size, "it was searched a moment ago")
    }

    @Test
    fun `a list that is too long says so, and keeps the newest`() = test {
        link(github = 1_001, gitea = 501)
        signIn("jane")
        val all = ask<Repositories>("GET", "/repositories")
        assertEquals(1_500, all.list.size)
        val names = all.list.map { it.name }
        assertTrue(names.containsAll(listOf("jane/app-1001", "jane/tool-501")))
        assertTrue("jane/app-1" !in names && "jane/tool-1" !in names)
        assertContains(all.problems[0], "more than 500 repositories on git.test")
        assertContains(all.problems[1], "more than 1000 repositories on github.com")
    }

    @Test
    fun `a page that does not come is not left out silently`() = test {
        link(github = 230, gitea = 20)
        missingPage = 2
        signIn("jane")
        val all = ask<Repositories>("GET", "/repositories")
        assertEquals(150, all.list.size)
        assertEquals(
            listOf("github.com did not list all of your repositories. Try it again."),
            all.problems,
        )
    }
}
