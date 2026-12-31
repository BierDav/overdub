@file:OptIn(
    InternalSerializationApi::class,
    ExperimentalSerializationApi::class,
    at.quickme.overdub.OverdubCompilerApi::class,
    at.quickme.overdub.OverdubInternalApi::class,
)
@file:Suppress(
    "UNCHECKED_CAST",
    "unused",
    "INVISIBLE_MEMBER",
    "INVISIBLE_REFERENCE",
) // the constructor with annotations is only meant for generated code, which is what this stands in

// for

// Only for apps that use kotlinx.serialization. Compiled into the app module, called from patches.
package at.quickme.overdub.templates

import kotlin.reflect.KClass
import kotlinx.serialization.*
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.*

/**
 * Sealed classes: the library looks up the serializer by `value::class`, but objects of patch
 * classes share a few native classes. So the right serializer is chosen here, and the library gets
 * a table with only the native class of this object.
 */
internal class OverdubSealed<T : Any>(
    val name: String,
    val base: KClass<T>,
    val cs: Array<KClass<out T>>,
    val ss: Array<KSerializer<out T>>,
    val ann: Array<Annotation>,
) : KSerializer<T> {
    private val all = SealedClassSerializer(name, base, cs, ss, ann)
    private val one = arrayOfNulls<KSerializer<T>>(cs.size)
    override val descriptor: SerialDescriptor
        get() = all.descriptor

    override fun serialize(encoder: Encoder, value: T) {
        val i = if (value is at.quickme.overdub.IObj) cs.indexOf(value.overdubH().c.kls) else -1
        encoder.encodeSerializableValue(
            if (i < 0) all
            else
                one[i]
                    ?: SealedClassSerializer(
                            name,
                            base,
                            arrayOf(value::class as KClass<out T>),
                            arrayOf(ss[i]),
                            ann,
                        )
                        .also { one[i] = it },
            value,
        )
    }

    override fun deserialize(decoder: Decoder): T = decoder.decodeSerializableValue(all)
}

internal inline fun <T : Any> overdubSealed(
    serialName: String,
    baseClass: KClass<T>,
    subclasses: Array<KClass<out T>>,
    subclassSerializers: Array<KSerializer<out T>>,
): KSerializer<T> =
    OverdubSealed(serialName, baseClass, subclasses, subclassSerializers, emptyArray())

internal inline fun <T : Any> overdubSealed(
    serialName: String,
    baseClass: KClass<T>,
    subclasses: Array<KClass<out T>>,
    subclassSerializers: Array<KSerializer<out T>>,
    classAnnotations: Array<Annotation>,
): KSerializer<T> =
    OverdubSealed(serialName, baseClass, subclasses, subclassSerializers, classAnnotations)
