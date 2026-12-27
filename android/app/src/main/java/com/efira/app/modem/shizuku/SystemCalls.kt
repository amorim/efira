package com.efira.app.modem.shizuku

import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.Parcelable
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

/**
 * Reflection over classes Android hides from apps (telephony's interface, the activity service, OEM classes). They
 * differ between releases, so nothing is compiled against them.
 */
internal object Hidden {
    private val lifted: Boolean by lazy {
        // Since Android 9 hidden classes and methods look missing to apps. The exemption is applied when a hidden class
        // is first needed, not at app start.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) runCatching { HiddenApiBypass.addHiddenApiExemptions("L") }
        true
    }

    /** Must run before the app first touches a hidden class (a test rig run by the shell needs none). */
    fun lift() {
        lifted
    }

    private val byName = ConcurrentHashMap<Class<*>, Map<String, List<Method>>>()

    /** A class's public methods by name, cached per class: telephony's interface has hundreds. */
    fun methods(type: Class<*>): Map<String, List<Method>> = byName.getOrPut(type) { type.methods.groupBy { it.name } }

    /** Method [name] of class [typeName] taking [parameters] values; null when this Android lacks it. */
    fun method(typeName: String, name: String, parameters: Int): Method? {
        lift()
        val type = runCatching { Class.forName(typeName) }.getOrNull() ?: return null
        return methods(type)[name]?.firstOrNull { it.parameterCount == parameters }
    }

    /**
     * The transaction code of [call] on [interfaceName] in this Android, as the shell's `service call` needs it. AIDL
     * keeps each as a constant in the interface's Stub. Throws when there is no such call.
     */
    fun number(interfaceName: String, call: String): Int {
        lift()
        return numberIn(Class.forName("$interfaceName\$Stub"), call) ?: throw NoSuchCall("$interfaceName.$call")
    }

    private fun numberIn(stub: Class<*>, call: String): Int? = runCatching {
        stub.getDeclaredField(NUMBER_PREFIX + call).let { constant ->
            constant.isAccessible = true
            constant.getInt(null)
        }
    }.getOrNull()

    /** The calls of AIDL interface [kind] by transaction code; empty when its Stub can't be loaded. */
    fun numbered(kind: Class<*>): Map<Int, Method> {
        val stub = runCatching { Class.forName(kind.name + "\$Stub", false, kind.classLoader) }.getOrNull() ?: return emptyMap()
        val found = HashMap<Int, Method>()
        for (method in kind.methods) numberIn(stub, method.name)?.let { found[it] = method }
        return found
    }

    private const val NUMBER_PREFIX = "TRANSACTION_"
}

/** This Android has no call of that name, or none that accepts the given values. */
internal class NoSuchCall(val call: String) : IOException("this Android has no $call")

/** [Method.invoke], rethrowing the method's own exception instead of reflection's wrapper. */
internal fun Method.callOn(target: Any?, vararg values: Any?): Any? {
    val outcome = runCatching { invoke(target, *values) }
    val failure = outcome.exceptionOrNull() ?: return outcome.getOrNull()
    throw (failure as? InvocationTargetException)?.targetException ?: failure
}

/** Wraps service binder [this] as interface [interfaceName], through the interface's Stub. */
internal fun IBinder.asHidden(interfaceName: String, loader: ClassLoader? = null): Any {
    val stub = Class.forName("$interfaceName\$Stub", true, loader ?: Hidden::class.java.classLoader)
    val made = stub.getMethod("asInterface", IBinder::class.java).callOn(null, this)
    return made ?: throw IOException("$interfaceName makes nothing of its service's binder")
}

/**
 * A system object (a service by its interface, or a manager) called by method name. Releases add parameters (caller,
 * feature, a flag) at the end or in the middle, so the given values are matched by type ([laidOut]) onto whichever
 * signature this Android has; of several that fit, the shortest.
 *
 * [caller] is the package passed where a call asks for the caller.
 */
internal class Remote(val target: Any, private val caller: () -> String) {
    private val calls: Map<String, List<Method>> get() = Hidden.methods(target.javaClass)

    /** Whether this Android has a call of that name, with exactly [parameters] parameters when given. */
    fun has(call: String, parameters: Int? = null): Boolean = calls[call].orEmpty().any { parameters == null || it.parameterCount == parameters }

    /** Makes the call; throws [NoSuchCall] when no signature accepts [given], or whatever the call threw. */
    fun call(call: String, vararg given: Any?): Any? {
        var form: Method? = null
        var values: Array<Any?>? = null
        for (candidate in calls[call].orEmpty()) {
            if (form != null && candidate.parameterCount >= form.parameterCount) continue
            values = laidOut(candidate.parameterTypes, given, caller) ?: continue
            form = candidate
        }
        return (form ?: throw NoSuchCall(call)).callOn(target, *(values ?: emptyArray()))
    }
}

/**
 * Maps [given] onto parameters of [types]. Each value goes, in order, to the next parameter that can hold it; numbers
 * fit any numeric type, converted (a mask is a long in one release and an int in another). Skipped parameters get
 * defaults: the first String is the caller's package ([caller]) unless a String was given before it, numbers 0,
 * booleans false, anything else null. Null when a value is left over.
 */
internal fun laidOut(types: Array<Class<*>>, given: Array<out Any?>, caller: () -> String): Array<Any?>? {
    if (given.size > types.size) return null
    val values = arrayOfNulls<Any>(types.size)
    var next = 0
    var callerNamed = false
    for ((place, type) in types.withIndex()) {
        val text = type == String::class.java
        if (next < given.size && suits(given[next], type)) {
            val value = given[next++]
            values[place] = if (value is Number && type.isPrimitive) shaped(value, type) else value
            callerNamed = callerNamed || text
        } else if (text && !callerNamed) {
            values[place] = caller()
            callerNamed = true
        } else if (type.isPrimitive) {
            values[place] = unset(type)
        }
    }
    return values.takeIf { next == given.size }
}

private fun suits(value: Any?, type: Class<*>): Boolean = when {
    value == null -> !type.isPrimitive
    !type.isPrimitive -> type.isInstance(value)
    type == java.lang.Boolean.TYPE -> value is Boolean
    type == Character.TYPE -> value is Char
    else -> value is Number
}

private fun shaped(number: Number, type: Class<*>): Any = when (type) {
    Integer.TYPE -> number.toInt()
    java.lang.Long.TYPE -> number.toLong()
    java.lang.Short.TYPE -> number.toShort()
    java.lang.Byte.TYPE -> number.toByte()
    java.lang.Float.TYPE -> number.toFloat()
    java.lang.Double.TYPE -> number.toDouble()
    else -> number
}

/** A primitive's default value: 0, false. */
internal fun unset(type: Class<*>): Any? = if (type == Void.TYPE) null else java.lang.reflect.Array.get(java.lang.reflect.Array.newInstance(type, 1), 0)

/**
 * A runtime implementation of a hidden AIDL callback interface. The system only asks such an object for its binder,
 * and this binder unpacks the interface's calls itself. [heard] gets each call's name and arguments on a binder thread;
 * a call the interface's classes don't describe arrives with an empty name and no values.
 */
internal class Ear(kind: Class<*>, private val heard: (call: String, carried: List<Any?>) -> Unit) {
    private val calls = Hidden.numbered(kind)
    private val named: String = runCatching { kind.getField("DESCRIPTOR").get(null) as? String }.getOrNull() ?: kind.name

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            val call = calls[code]
            // Codes above the interface's range are Binder's own: ping, interface descriptor, dump.
            if (call == null && code > IBinder.LAST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
            // Every call starts with the interface name; enforcing it is the only way past it. The result is ignored.
            runCatching { data.enforceInterface(named) }
            heard(call?.name.orEmpty(), if (call == null) emptyList() else carried(data, call.parameterTypes))
            reply?.writeNoException()
            return true
        }
    }

    /** The object to pass to the system. */
    val listener: Any = Proxy.newProxyInstance(kind.classLoader, arrayOf(kind)) { self, method, values ->
        when {
            method.name == "asBinder" && values.isNullOrEmpty() -> binder
            method.declaringClass != Any::class.java -> {
                // An in-process call: nothing was parcelled.
                heard(method.name, values?.asList().orEmpty())
                unset(method.returnType)
            }
            method.name == "equals" -> self === values?.firstOrNull()
            method.name == "hashCode" -> System.identityHashCode(self)
            else -> "Ear(${kind.simpleName})"
        }
    }

    private companion object {
        /** Parcel readers for the types AIDL handles natively. */
        val READS: Map<Class<*>, (Parcel) -> Any?> = mapOf(
            Integer.TYPE to { parcel -> parcel.readInt() },
            java.lang.Long.TYPE to { parcel -> parcel.readLong() },
            java.lang.Boolean.TYPE to { parcel -> parcel.readInt() != 0 },
            java.lang.Byte.TYPE to { parcel -> parcel.readByte() },
            java.lang.Float.TYPE to { parcel -> parcel.readFloat() },
            java.lang.Double.TYPE to { parcel -> parcel.readDouble() },
            String::class.java to { parcel -> parcel.readString() },
            ByteArray::class.java to { parcel -> parcel.createByteArray() },
            IntArray::class.java to { parcel -> parcel.createIntArray() },
            LongArray::class.java to { parcel -> parcel.createLongArray() },
            Array<String>::class.java to { parcel -> parcel.createStringArray() },
            IBinder::class.java to { parcel -> parcel.readStrongBinder() },
        )

        /** A call's arguments up to the first unreadable one (past it, the layout is unknown). */
        fun carried(data: Parcel, types: Array<Class<*>>): List<Any?> {
            val values = ArrayList<Any?>(types.size)
            for (type in types) {
                val read = READS[type] ?: parcelable(type) ?: break
                values += runCatching { read(data) }.getOrElse { return values }
            }
            return values
        }

        /** A Parcelable: a presence marker, then whatever its class's CREATOR reads. */
        private fun parcelable(type: Class<*>): ((Parcel) -> Any?)? {
            if (!Parcelable::class.java.isAssignableFrom(type)) return null
            val creator = runCatching { type.getField("CREATOR").takeIf { Modifier.isStatic(it.modifiers) }?.get(null) as? Parcelable.Creator<*> }.getOrNull() ?: return null
            return { parcel -> if (parcel.readInt() == 0) null else creator.createFromParcel(parcel) }
        }
    }
}

/**
 * A hand-built transaction for a service none of whose classes can be loaded: the interface name as the service reports
 * it, then [write], sent as code [number]; [read] parses the reply once it holds no exception.
 */
internal fun <T> IBinder.callByNumber(number: Int, write: Parcel.() -> Unit, read: Parcel.() -> T): T {
    val named = interfaceDescriptor ?: throw IOException("the service does not say what it is")
    return transactNumbered(named, number, write, read)
}

/** As [callByNumber], for a caller that already knows the AIDL interface name. */
internal fun <T> IBinder.callByNumberAs(interfaceName: String, number: Int, write: Parcel.() -> Unit, read: Parcel.() -> T): T =
    transactNumbered(interfaceName, number, write, read)

private fun <T> IBinder.transactNumbered(named: String, number: Int, write: Parcel.() -> Unit, read: Parcel.() -> T): T {
    val request = Parcel.obtain()
    val answer = Parcel.obtain()
    try {
        request.writeInterfaceToken(named)
        request.write()
        if (!transact(number, request, answer, 0)) throw IOException("$named has no call number $number")
        answer.readException()
        return answer.read()
    } finally {
        answer.recycle()
        request.recycle()
    }
}
