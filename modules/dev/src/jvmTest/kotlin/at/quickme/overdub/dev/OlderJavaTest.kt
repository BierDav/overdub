package at.quickme.overdub.dev

import kotlin.jvm.internal.CallableReference
import kotlin.jvm.internal.ClassBasedDeclarationContainer
import kotlin.test.Test
import kotlin.test.assertNull

class OlderJavaTest {
    /** An older Java than 21 cannot load any class of iroh. */
    private class WithoutIroh : ClassLoader(getPlatformClassLoader()) {
        override fun findClass(name: String): Class<*> {
            val file = name.replace('.', '/') + ".class"
            val bytes =
                if (name.startsWith("computer.iroh.")) null
                else OlderJavaTest::class.java.classLoader.getResourceAsStream(file)?.readBytes()
            return defineClass(name, bytes ?: throw ClassNotFoundException(name), 0, bytes.size)
        }
    }

    @Test
    fun `an app can ask for the reason without loading iroh`() {
        val question = ::whyNoIroh as CallableReference
        val file = (question.owner as ClassBasedDeclarationContainer).jClass.name
        assertNull(WithoutIroh().loadClass(file).getMethod(question.name).invoke(null))
    }
}
