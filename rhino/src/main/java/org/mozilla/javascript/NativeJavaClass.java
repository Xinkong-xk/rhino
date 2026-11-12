/* -*- Mode: java; tab-width: 8; indent-tabs-mode: nil; c-basic-offset: 4 -*-
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */

package org.mozilla.javascript;

import java.lang.reflect.Array;
import java.lang.reflect.Modifier;
import java.util.Map;
import org.mozilla.javascript.mapped.JavascriptMappingContext;
import org.mozilla.javascript.mapped.JavascriptMappingNamespaceProvider;

/**
 * This class reflects Java classes into the JavaScript environment, mainly for constructors and
 * static members.
 *
 * @author Mike Shaver
 * @see NativeJavaArray
 * @see NativeJavaObject
 * @see NativeJavaPackage
 */
public class NativeJavaClass extends NativeJavaObject implements Function {

    private static final long serialVersionUID = -6460763940409461664L;

    // Special property for getting the underlying Java class object.
    static final String javaClassPropertyName = "__javaObject__";

    private Map<String, FieldAndMethods> namedStaticFieldAndMethods;

    private Map<String, FieldAndMethods> officialStaticFieldAndMethods;

    public NativeJavaClass() {}

    public NativeJavaClass(Scriptable scope, Class<?> cl) {
        this(scope, cl, false);
    }

    public NativeJavaClass(Scriptable scope, Class<?> cl, boolean isAdapter) {
        super(scope, cl, null, isAdapter);
    }

    @Override
    protected void initMembers() {
        Class<?> cl = (Class<?>) javaObject;

        members = JavaMembers.lookupClass(parent, cl, cl, isAdapter);

        namedStaticFieldAndMethods = members.getFieldAndMethodsObjects(this, cl, true, false);

        officialStaticFieldAndMethods = members.getFieldAndMethodsObjects(this, cl, true, true);
    }

    @Override
    public String getClassName() {
        return "JavaClass";
    }

    @Override
    public boolean has(String name, Scriptable start) {
        return members.has(name, true) || javaClassPropertyName.equals(name);
    }

    @Override
    public Object get(String name, Scriptable start) {
        // When used as a constructor, ScriptRuntime.newObject() asks
        // for our prototype to create an object of the correct type.
        if (name.equals("prototype")) {
            return null;
        }

        JavascriptMappingNamespaceProvider provider = JavascriptMappingContext.getProvider();

        boolean official =
                provider != null
                        && provider.getCurrentNamespace() == provider.getOfficialNamespace();

        Map<String, FieldAndMethods> activeFieldAndMethods =
                official ? officialStaticFieldAndMethods : namedStaticFieldAndMethods;

        if (activeFieldAndMethods != null) {
            Object result = activeFieldAndMethods.get(name);

            if (result != null) {
                return result;
            }
        }

        if (members.has(name, true)) {
            return members.get(this, name, javaObject, true);
        }

        Context cx = Context.getContext();
        Scriptable scope = ScriptableObject.getTopLevelScope(start);
        WrapFactory wrapFactory = cx.getWrapFactory();

        if (javaClassPropertyName.equals(name)) {
            return wrapFactory.wrap(cx, scope, javaObject, ScriptRuntime.ClassClass);
        }

        Class<?> nestedClass = findNestedClass(getClassObject(), name);

        if (nestedClass != null) {
            Scriptable nestedValue = wrapFactory.wrapJavaClass(cx, scope, nestedClass);
            nestedValue.setParentScope(this);
            return nestedValue;
        }

        throw members.reportMemberNotFound(name);
    }

    @Override
    public void put(String name, Scriptable start, Object value) {
        members.put(this, name, javaObject, value, true);
    }

    @Override
    public Object[] getIds() {
        return members.getIds(true);
    }

    public Class<?> getClassObject() {
        return (Class<?>) super.unwrap();
    }

    @Override
    public Object getDefaultValue(Class<?> hint) {
        if (hint == null || hint == ScriptRuntime.StringClass) {
            return this.toString();
        }
        if (hint == ScriptRuntime.BooleanClass) {
            return Boolean.TRUE;
        }
        if (hint == ScriptRuntime.NumberClass) {
            return ScriptRuntime.NaNobj;
        }
        return this;
    }

    @Override
    public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
        // If it looks like a "cast" of an object to this class type,
        // walk the prototype chain to see if there's a wrapper of a
        // object that's an instanceof this class.
        if (args.length == 1 && args[0] instanceof Scriptable) {
            Class<?> c = getClassObject();
            Scriptable p = (Scriptable) args[0];

            do {
                if (p instanceof Wrapper) {
                    Object o = ((Wrapper) p).unwrap();
                    if (c.isInstance(o)) {
                        return p;
                    }
                }

                p = p.getPrototype();
            } while (p != null);
        }

        return construct(cx, scope, args);
    }

    @Override
    public Scriptable construct(Context cx, Scriptable scope, Object[] args) {
        Class<?> classObject = getClassObject();
        int modifiers = classObject.getModifiers();

        if (!(Modifier.isInterface(modifiers) || Modifier.isAbstract(modifiers))) {
            NativeJavaMethod ctors = members.ctors;
            int index = ctors.findCachedFunction(cx, args);

            if (index < 0) {
                String sig = NativeJavaMethod.scriptSignature(args);
                throw Context.reportRuntimeErrorById(
                        "msg.no.java.ctor", classObject.getName(), sig);
            }

            // Found the constructor, so try invoking it.
            return constructSpecific(cx, scope, args, ctors.methods[index]);
        }

        if (args.length == 0) {
            throw Context.reportRuntimeErrorById("msg.adapter.zero.args");
        }

        Scriptable topLevel = ScriptableObject.getTopLevelScope(this);
        String msg = "";

        try {
            // When running on Android create an InterfaceAdapter since our
            // bytecode generation won't work on Dalvik VM.
            if ("Dalvik".equals(System.getProperty("java.vm.name")) && classObject.isInterface()) {
                Object obj =
                        createInterfaceAdapter(
                                classObject, ScriptableObject.ensureScriptableObject(args[0]));
                return cx.getWrapFactory().wrapAsJavaObject(cx, scope, obj, null);
            }

            // use JavaAdapter to construct a new class on the fly that
            // implements/extends this interface/abstract class.
            Object v = topLevel.get("JavaAdapter", topLevel);

            if (v != NOT_FOUND) {
                // Args are (interface, js object)
                Object[] adapterArgs = {this, args[0]};
                return ((Constructable) v).construct(cx, topLevel, adapterArgs);
            }
        } catch (Exception ex) {
            // fall through to error
            String m = ex.getMessage();
            if (m != null) {
                msg = m;
            }
        }

        throw Context.reportRuntimeErrorById("msg.cant.instantiate", msg, classObject.getName());
    }

    static Scriptable constructSpecific(
            Context cx, Scriptable scope, Object[] args, MemberBox ctor) {

        Object instance = constructInternal(args, ctor);

        // We need to force it to be wrapped, because construct has to return a Scriptable.
        Scriptable topLevel = ScriptableObject.getTopLevelScope(scope);
        return cx.getWrapFactory().wrapNewObject(cx, topLevel, instance);
    }

    static Object constructInternal(Object[] args, MemberBox ctor) {
        Class<?>[] argTypes = ctor.argTypes;

        if (ctor.vararg) {
            // Marshall the explicit parameters.
            Object[] newArgs = new Object[argTypes.length];

            for (int i = 0; i < argTypes.length - 1; i++) {
                newArgs[i] = Context.jsToJava(args[i], argTypes[i]);
            }

            Object varArgs;

            // Handle special situation where a single variable parameter
            // is given and it is a Java or ECMA array.
            if (args.length == argTypes.length
                    && (args[args.length - 1] == null
                            || args[args.length - 1] instanceof NativeArray
                            || args[args.length - 1] instanceof NativeJavaArray)) {

                varArgs = Context.jsToJava(args[args.length - 1], argTypes[argTypes.length - 1]);
            } else {
                Class<?> componentType = argTypes[argTypes.length - 1].getComponentType();

                varArgs = Array.newInstance(componentType, args.length - argTypes.length + 1);

                for (int i = 0; i < Array.getLength(varArgs); i++) {
                    Object value = Context.jsToJava(args[argTypes.length - 1 + i], componentType);
                    Array.set(varArgs, i, value);
                }
            }

            newArgs[argTypes.length - 1] = varArgs;
            args = newArgs;
        } else {
            Object[] origArgs = args;

            for (int i = 0; i < args.length; i++) {
                Object arg = args[i];
                Object x = Context.jsToJava(arg, argTypes[i]);

                if (x != arg) {
                    if (args == origArgs) {
                        args = origArgs.clone();
                    }
                    args[i] = x;
                }
            }
        }

        return ctor.newInstance(args);
    }

    @Override
    public String toString() {
        return "[JavaClass " + getClassObject().getName() + "]";
    }

    /** Determines if prototype is a wrapped Java object and performs a Java instanceof. */
    @Override
    public boolean hasInstance(Scriptable value) {
        if (value instanceof Wrapper && !(value instanceof NativeJavaClass)) {
            Object instance = ((Wrapper) value).unwrap();
            return getClassObject().isInstance(instance);
        }

        return false;
    }

    /**
     * Finds a nested class using the current mapping namespace.
     *
     * <p>When no mapping provider is active, the original Rhino lookup behavior is preserved.
     */
    private Class<?> findNestedClass(Class<?> parentClass, String name) {
        JavascriptMappingNamespaceProvider provider = JavascriptMappingContext.getProvider();

        if (provider == null) {
            return findNestedClassUnmapped(parentClass, name);
        }

        int namespace = provider.getCurrentNamespace();

        for (Class<?> nestedClass : parentClass.getDeclaredClasses()) {
            String mappedName = provider.mapClassName(nestedClass, namespace);

            if (mappedName == null) {
                continue;
            }

            if (name.equals(getSimpleClassName(mappedName))) {
                return nestedClass;
            }
        }

        return null;
    }

    /** Preserves Rhino's original nested class lookup behavior. */
    private static Class<?> findNestedClassUnmapped(Class<?> parentClass, String name) {
        String nestedClassName = parentClass.getName() + '$' + name;
        ClassLoader loader = parentClass.getClassLoader();

        if (loader == null) {
            return Kit.classOrNull(nestedClassName);
        }

        return Kit.classOrNull(loader, nestedClassName);
    }

    /** Extracts the simple name from a JVM binary or internal class name. */
    private static String getSimpleClassName(String className) {
        int separator =
                Math.max(
                        className.lastIndexOf('$'),
                        Math.max(className.lastIndexOf('/'), className.lastIndexOf('.')));

        return className.substring(separator + 1);
    }

    @Override
    public boolean equals(Object obj) {
        return super.equals(obj);
    }

    @Override
    public int hashCode() {
        return super.hashCode();
    }
}
