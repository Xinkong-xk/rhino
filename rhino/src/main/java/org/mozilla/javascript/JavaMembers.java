package org.mozilla.javascript;

import static java.lang.reflect.Modifier.isProtected;
import static java.lang.reflect.Modifier.isPublic;

import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.security.AccessControlContext;
import java.security.AllPermission;
import java.security.Permission;
import java.util.*;
import org.mozilla.javascript.mapped.JavascriptMappingContext;
import org.mozilla.javascript.mapped.JavascriptMappingNamespaceProvider;

/**
 * @author Mike Shaver
 * @author Norris Boyd
 * @see NativeJavaObject
 * @see NativeJavaClass
 */
class JavaMembers {

    private static final boolean STRICT_REFLECTIVE_ACCESS = isModularJava();

    private static final Permission allPermission = new AllPermission();

    private Class<?> cl;

    /** A complete member cache for one mapping namespace. */
    private static final class MemberCache {

        final Map<String, Object> members = new HashMap<>();

        final Map<String, Object> staticMembers = new HashMap<>();

        Map<String, FieldAndMethods> fieldAndMethods;

        Map<String, FieldAndMethods> staticFieldAndMethods;
    }

    private final MemberCache namedCache = new MemberCache();

    private final MemberCache officialCache = new MemberCache();

    NativeJavaMethod ctors; // we use NativeJavaMethod for ctor overload resolution

    JavaMembers(Scriptable scope, Class<?> cl, boolean includeProtected) {
        try (Context cx = ContextFactory.getGlobal().enterContext()) {
            ClassShutter shutter = cx.getClassShutter();

            if (shutter != null && !shutter.visibleToScripts(cl.getName())) {
                throw Context.reportRuntimeErrorById("msg.access.prohibited", cl.getName());
            }

            this.cl = cl;

            boolean includePrivate = cx.hasFeature(Context.FEATURE_ENHANCED_JAVA_ACCESS);

            reflect(cx, scope, includeProtected, includePrivate);
        }
    }

    /** Returns the mapping provider associated with the current script context. */
    private static JavascriptMappingNamespaceProvider getMappingProvider() {
        return JavascriptMappingContext.getProvider();
    }

    /**
     * Returns the active member cache.
     *
     * <p>The namespace is queried dynamically so that the same JavaMembers instance can switch
     * between NAMED and OFFICIAL namespaces.
     */
    private MemberCache getActiveCache() {
        JavascriptMappingNamespaceProvider provider = getMappingProvider();

        if (provider == null) {
            return namedCache;
        }

        return provider.getCurrentNamespace() == provider.getOfficialNamespace()
                ? officialCache
                : namedCache;
    }

    private String mapMethodName(Method method, int namespace) {
        if (getMappingProvider() == null) {
            return method.getName();
        }

        String mappedName = getMappingProvider().mapMethodName(method, namespace);

        return mappedName != null ? mappedName : method.getName();
    }

    private String mapFieldName(Field field, int namespace) {
        if (getMappingProvider() == null) {
            return field.getName();
        }

        String mappedName = getMappingProvider().mapFieldName(field, namespace);

        return mappedName != null ? mappedName : field.getName();
    }

    /** Returns the method name in the currently active namespace. */
    String getMethodName(Method method) {
        if (getMappingProvider() == null) {
            return method.getName();
        }

        return mapMethodName(method, getMappingProvider().getCurrentNamespace());
    }

    /** Returns the field name in the currently active namespace. */
    String getFieldName(Field field) {
        if (getMappingProvider() == null) {
            return field.getName();
        }

        return mapFieldName(field, getMappingProvider().getCurrentNamespace());
    }

    /** This method returns true if we are on a modular version of Java (Java 11 or up). */
    private static boolean isModularJava() {
        try {
            Class.class.getMethod("getModule");
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    boolean has(String name, boolean isStatic) {
        MemberCache cache = getActiveCache();

        Map<String, Object> ht = isStatic ? cache.staticMembers : cache.members;

        Object obj = ht.get(name);

        if (obj != null) {
            return true;
        }

        return findExplicitFunction(name, isStatic) != null;
    }

    Object get(Scriptable scope, String name, Object javaObject, boolean isStatic) {
        MemberCache cache = getActiveCache();

        Map<String, Object> ht = isStatic ? cache.staticMembers : cache.members;

        Object member = ht.get(name);

        if (!isStatic && member == null) {
            // Try to get static member from instance (LC3).
            member = cache.staticMembers.get(name);
        }

        if (member == null) {
            member = getExplicitFunction(scope, name, javaObject, isStatic);

            if (member == null) {
                return Scriptable.NOT_FOUND;
            }
        }

        if (member instanceof Scriptable) {
            return member;
        }

        Context cx = Context.getContext();

        Object rval;
        Class<?> type;

        try {
            Field field = (Field) member;

            rval = field.get(isStatic ? null : javaObject);
            type = field.getType();
        } catch (Exception ex) {
            throw Context.throwAsScriptRuntimeEx(ex);
        }

        // Need to wrap the object before we return it.
        scope = ScriptableObject.getTopLevelScope(scope);

        return cx.getWrapFactory().wrap(cx, scope, rval, type);
    }

    void put(Scriptable scope, String name, Object javaObject, Object value, boolean isStatic) {
        MemberCache cache = getActiveCache();

        Map<String, Object> ht = isStatic ? cache.staticMembers : cache.members;

        Object member = ht.get(name);

        if (!isStatic && member == null) {
            // Try to get static member from instance (LC3).
            member = cache.staticMembers.get(name);
        }

        if (member == null) {
            throw reportMemberNotFound(name);
        }

        if (member instanceof FieldAndMethods) {
            FieldAndMethods fam = (FieldAndMethods) member;
            member = fam.field;
        }

        if (!(member instanceof Field)) {
            String str = (member == null) ? "msg.java.internal.private" : "msg.java.method.assign";

            throw Context.reportRuntimeErrorById(str, name);
        }

        Field field = (Field) member;

        Object javaValue = Context.jsToJava(value, field.getType());

        try {
            field.set(
                    isStatic || Modifier.isStatic(field.getModifiers()) ? null : javaObject,
                    javaValue);
        } catch (IllegalAccessException accessEx) {
            if ((field.getModifiers() & Modifier.FINAL) != 0) {
                // Treat Java final the same as JavaScript [[READONLY]].
                return;
            }

            throw Context.throwAsScriptRuntimeEx(accessEx);
        } catch (IllegalArgumentException argEx) {
            throw Context.reportRuntimeErrorById(
                    "msg.java.internal.field.type",
                    value == null ? "null" : value.getClass().getName(),
                    field,
                    javaObject == null ? "null" : javaObject.getClass().getName());
        }
    }

    Object[] getIds(boolean isStatic) {
        MemberCache cache = getActiveCache();

        Map<String, Object> map = isStatic ? cache.staticMembers : cache.members;

        return map.keySet().toArray(new Object[0]);
    }

    static String javaSignature(Class<?> type) {
        if (!type.isArray()) {
            return type.getName();
        }

        int arrayDimension = 0;

        do {
            ++arrayDimension;
            type = type.getComponentType();
        } while (type.isArray());

        String name = type.getName();
        String suffix = "[]";

        if (arrayDimension == 1) {
            return name.concat(suffix);
        }

        int length = name.length() + arrayDimension * suffix.length();

        StringBuilder sb = new StringBuilder(length);
        sb.append(name);

        while (arrayDimension != 0) {
            --arrayDimension;
            sb.append(suffix);
        }

        return sb.toString();
    }

    static String liveConnectSignature(Class<?>[] argTypes) {
        int N = argTypes.length;

        if (N == 0) {
            return "()";
        }

        StringBuilder sb = new StringBuilder();

        sb.append('(');

        for (int i = 0; i != N; ++i) {
            if (i != 0) {
                sb.append(',');
            }

            sb.append(javaSignature(argTypes[i]));
        }

        return sb.append(')').toString();
    }

    private MemberBox findExplicitFunction(String name, boolean isStatic) {
        int sigStart = name.indexOf('(');

        if (sigStart < 0) {
            return null;
        }

        MemberCache cache = getActiveCache();

        Map<String, Object> ht = isStatic ? cache.staticMembers : cache.members;

        MemberBox[] methodsOrCtors = null;

        boolean isCtor = isStatic && sigStart == 0;

        if (isCtor) {
            // Explicit request for an overloaded constructor.
            methodsOrCtors = ctors.methods;
        } else {
            // Explicit request for an overloaded method.
            String trueName = name.substring(0, sigStart);

            Object obj = ht.get(trueName);

            if (!isStatic && obj == null) {
                // Try to get static member from instance (LC3).
                obj = cache.staticMembers.get(trueName);
            }

            if (obj instanceof NativeJavaMethod) {
                NativeJavaMethod njm = (NativeJavaMethod) obj;
                methodsOrCtors = njm.methods;
            }
        }

        if (methodsOrCtors != null) {
            for (MemberBox methodsOrCtor : methodsOrCtors) {
                Class<?>[] type = methodsOrCtor.argTypes;

                String sig = liveConnectSignature(type);

                if (isCtor) {
                    if (sigStart + sig.length() == name.length()
                            && name.regionMatches(sigStart, sig, 0, sig.length())) {
                        return methodsOrCtor;
                    }
                } else {
                    String mappedName = getMethodName(methodsOrCtor.method());

                    if (!name.substring(0, sigStart).equals(mappedName)) {
                        continue;
                    }

                    if (sigStart + sig.length() == name.length()
                            && name.regionMatches(sigStart, sig, 0, sig.length())) {
                        return methodsOrCtor;
                    }
                }
            }
        }

        return null;
    }

    private Object getExplicitFunction(
            Scriptable scope, String name, Object javaObject, boolean isStatic) {
        MemberCache cache = getActiveCache();

        Map<String, Object> ht = isStatic ? cache.staticMembers : cache.members;

        Object member = null;

        MemberBox methodOrCtor = findExplicitFunction(name, isStatic);

        if (methodOrCtor != null) {
            Scriptable prototype = ScriptableObject.getFunctionPrototype(scope);

            if (methodOrCtor.isCtor()) {
                NativeJavaConstructor fun = new NativeJavaConstructor(methodOrCtor);

                fun.setPrototype(prototype);

                member = fun;

                ht.put(name, fun);
            } else {
                String trueName = name.substring(0, name.indexOf('('));

                member = ht.get(trueName);

                if (member instanceof NativeJavaMethod
                        && ((NativeJavaMethod) member).methods.length > 1) {

                    NativeJavaMethod fun = new NativeJavaMethod(methodOrCtor, name);

                    fun.setPrototype(prototype);

                    ht.put(name, fun);

                    member = fun;
                }
            }
        }

        return member;
    }

    /** Retrieves mapping of methods to accessible methods for a class. */
    private Method[] discoverAccessibleMethods(
            Class<?> clazz, boolean includeProtected, boolean includePrivate) {
        Map<MethodSignature, Method> map = new HashMap<>();

        discoverAccessibleMethods(clazz, map, includeProtected, includePrivate);

        return map.values().toArray(new Method[0]);
    }

    @SuppressWarnings("deprecation")
    private void discoverAccessibleMethods(
            Class<?> clazz,
            Map<MethodSignature, Method> map,
            boolean includeProtected,
            boolean includePrivate) {
        if (isPublic(clazz.getModifiers()) || includePrivate) {
            try {
                if (includeProtected || includePrivate) {
                    while (clazz != null) {
                        try {
                            Method[] methods = clazz.getDeclaredMethods();

                            for (Method method : methods) {
                                int mods = method.getModifiers();

                                if (isPublic(mods) || isProtected(mods) || includePrivate) {

                                    Method registered = registerMethod(map, method);

                                    // We don't want to replace the deprecated
                                    // method here because it is not available
                                    // on Android.
                                    if (includePrivate && !registered.isAccessible()) {
                                        registered.setAccessible(true);
                                    }
                                }
                            }

                            Class<?>[] interfaces = clazz.getInterfaces();

                            for (Class<?> intface : interfaces) {
                                discoverAccessibleMethods(
                                        intface, map, includeProtected, includePrivate);
                            }

                            clazz = clazz.getSuperclass();

                        } catch (SecurityException e) {
                            // Fall back to Class.getMethods().
                            discoverPublicMethods(clazz, map);
                            break;
                        }
                    }
                } else {
                    discoverPublicMethods(clazz, map);
                }

                return;

            } catch (SecurityException e) {
                Context.reportWarning(
                        "Could not discover accessible methods of class "
                                + clazz.getName()
                                + " due to lack of privileges, attempting superclasses/interfaces.");
            }
        }

        Class<?>[] interfaces = clazz.getInterfaces();

        for (Class<?> intface : interfaces) {
            discoverAccessibleMethods(intface, map, includeProtected, includePrivate);
        }

        Class<?> superclass = clazz.getSuperclass();

        if (superclass != null) {
            discoverAccessibleMethods(superclass, map, includeProtected, includePrivate);
        }
    }

    void discoverPublicMethods(Class<?> clazz, Map<MethodSignature, Method> map) {
        Method[] methods = clazz.getMethods();

        for (Method method : methods) {
            registerMethod(map, method);
        }
    }

    static Method registerMethod(Map<MethodSignature, Method> map, Method method) {
        MethodSignature sig = new MethodSignature(method);

        // Array may contain methods with same parameter signature but
        // different return value. This is allowed in bytecode.
        return map.merge(sig, method, JavaMembers::getMoreConcreteMethod);
    }

    private static Method getMoreConcreteMethod(Method oldValue, Method newValue) {
        if (oldValue.getReturnType().equals(newValue.getReturnType())) {
            return oldValue;
        } else if (oldValue.getReturnType().isAssignableFrom(newValue.getReturnType())) {
            return newValue;
        } else {
            return oldValue;
        }
    }

    static final class MethodSignature {

        private final String name;

        private final Class<?>[] args;

        private MethodSignature(String name, Class<?>[] args) {
            this.name = name;
            this.args = args;
        }

        MethodSignature(Method method) {
            this(method.getName(), method.getParameterTypes());
        }

        @Override
        public boolean equals(Object o) {
            if (o instanceof MethodSignature) {
                MethodSignature ms = (MethodSignature) o;

                return ms.name.equals(name) && Arrays.equals(args, ms.args);
            }

            return false;
        }

        @Override
        public int hashCode() {
            return name.hashCode() ^ args.length;
        }
    }

    /**
     * Reflects Java members and builds both namespace caches.
     *
     * <p>Reflection is performed only once. The resulting methods and fields are indexed
     * independently in NAMED and OFFICIAL namespaces.
     */
    private void reflect(
            Context cx, Scriptable scope, boolean includeProtected, boolean includePrivate) {
        Method[] methods = discoverAccessibleMethods(cl, includeProtected, includePrivate);
        Field[] fields = getAccessibleFields(includeProtected, includePrivate);
        JavascriptMappingNamespaceProvider provider = getMappingProvider();
        int namedNamespace = provider == null ? -1 : provider.getNamedNamespace();
        int officialNamespace = provider == null ? -1 : provider.getOfficialNamespace();
        buildMemberCache(cx, scope, namedCache, methods, fields, provider, namedNamespace);
        buildMemberCache(cx, scope, officialCache, methods, fields, provider, officialNamespace);
        initializeConstructors(includePrivate);
    }

    /** Builds one complete namespace-specific member cache. */
    private void buildMemberCache(
            Context cx,
            Scriptable scope,
            MemberCache cache,
            Method[] methods,
            Field[] fields,
            JavascriptMappingNamespaceProvider provider,
            int namespace) {
        collectMethods(cache, methods, provider, namespace);
        wrapMethods(cx, scope, cache);
        collectFields(cache, scope, fields, provider, namespace);
    }

    /** Collects methods into the namespace-specific member maps. */
    private void collectMethods(
        MemberCache cache, Method[] methods, JavascriptMappingNamespaceProvider provider, int namespace) {

        for (Method method : methods) {
            boolean isStatic = Modifier.isStatic(method.getModifiers());

            Map<String, Object> ht = isStatic ? cache.staticMembers : cache.members;

            String name =
                    provider == null
                            ? method.getName()
                            : Objects.requireNonNullElse(
                                    provider.mapMethodName(method, namespace), method.getName());

            Object value = ht.get(name);

            if (value == null) {
                ht.put(name, method);
                continue;
            }

            ArrayList<Object> overloadedMethods;

            if (value instanceof ArrayList) {
                overloadedMethods = (ArrayList<Object>) value;
            } else {
                if (!(value instanceof Method)) {
                    Kit.codeBug();
                    return;
                }

                Method existing = (Method) value;

                if (Arrays.equals(existing.getParameterTypes(), method.getParameterTypes())) {

                    ht.put(name, getMoreConcreteMethod(existing, method));
                    continue;
                }

                overloadedMethods = new ArrayList<>();
                overloadedMethods.add(existing);

                ht.put(name, overloadedMethods);
            }

            boolean duplicate = false;

            for (int i = 0; i < overloadedMethods.size(); i++) {
                Method existing = (Method) overloadedMethods.get(i);

                if (Arrays.equals(existing.getParameterTypes(), method.getParameterTypes())) {

                    overloadedMethods.set(i, getMoreConcreteMethod(existing, method));

                    duplicate = true;
                    break;
                }
            }

            if (!duplicate) {
                overloadedMethods.add(method);
            }
        }
    }

    /** Replaces reflected Method objects with NativeJavaMethod objects. */
    @SuppressWarnings("unchecked")
    private void wrapMethods(Context cx, Scriptable scope, MemberCache cache) {
        for (int tableCursor = 0; tableCursor != 2; ++tableCursor) {
            boolean isStatic = tableCursor == 0;

            Map<String, Object> ht = isStatic ? cache.staticMembers : cache.members;

            for (Map.Entry<String, Object> entry : ht.entrySet()) {
                MemberBox[] methodBoxes;

                Object value = entry.getValue();

                if (value instanceof Method) {
                    methodBoxes = new MemberBox[1];

                    methodBoxes[0] = new MemberBox((Method) value);

                } else {
                    ArrayList<Object> overloadedMethods = (ArrayList<Object>) value;

                    int N = overloadedMethods.size();

                    if (N < 2) {
                        Kit.codeBug();
                    }

                    methodBoxes = new MemberBox[N];

                    for (int i = 0; i != N; ++i) {
                        Method method = (Method) overloadedMethods.get(i);

                        methodBoxes[i] = new MemberBox(method);
                    }
                }

                NativeJavaMethod fun = new NativeJavaMethod(methodBoxes);

                if (scope != null) {
                    ScriptRuntime.setFunctionProtoAndParent(fun, cx, scope, false);
                }

                entry.setValue(fun);
            }
        }
    }

    /** Collects fields and resolves field/method name conflicts. */
    private void collectFields(
            MemberCache cache,
            Scriptable scope,
            Field[] fields,
            JavascriptMappingNamespaceProvider provider,
            int namespace) {
        for (Field field : fields) {
            String name =
                    provider == null
                            ? field.getName()
                            : Objects.requireNonNullElse(
                                    provider.mapFieldName(field, namespace), field.getName());

            int mods = field.getModifiers();

            try {
                boolean isStatic = Modifier.isStatic(mods);

                Map<String, Object> ht = isStatic ? cache.staticMembers : cache.members;

                Object member = ht.get(name);

                if (member == null) {
                    ht.put(name, field);

                } else if (member instanceof NativeJavaMethod) {
                    NativeJavaMethod method = (NativeJavaMethod) member;

                    FieldAndMethods fam = new FieldAndMethods(scope, method.methods, field);

                    Map<String, FieldAndMethods> fmht =
                            isStatic ? cache.staticFieldAndMethods : cache.fieldAndMethods;

                    if (fmht == null) {
                        fmht = new HashMap<>();

                        if (isStatic) {
                            cache.staticFieldAndMethods = fmht;
                        } else {
                            cache.fieldAndMethods = fmht;
                        }
                    }

                    fmht.put(name, fam);

                    ht.put(name, fam);

                } else if (member instanceof Field) {
                    Field oldField = (Field) member;

                    // If this newly reflected field shadows an inherited
                    // field, then replace it.
                    if (oldField.getDeclaringClass().isAssignableFrom(field.getDeclaringClass())) {

                        ht.put(name, field);
                    }

                } else {
                    Kit.codeBug();
                }

            } catch (SecurityException e) {
                Context.reportWarning(
                        "Could not access field "
                                + name
                                + " of class "
                                + cl.getName()
                                + " due to lack of privileges.");
            }
        }
    }

    /** Constructors are namespace-independent and are initialized once. */
    private void initializeConstructors(boolean includePrivate) {
        Constructor<?>[] constructors = getAccessibleConstructors(includePrivate);

        MemberBox[] ctorMembers = new MemberBox[constructors.length];

        for (int i = 0; i != constructors.length; ++i) {
            ctorMembers[i] = new MemberBox(constructors[i]);
        }

        ctors = new NativeJavaMethod(ctorMembers, cl.getSimpleName());
    }

    private Constructor<?>[] getAccessibleConstructors(boolean includePrivate) {
        // The JVM currently doesn't allow changing access on
        // java.lang.Class constructors, so don't try.
        if (includePrivate && cl != ScriptRuntime.ClassClass) {
            try {
                Constructor<?>[] cons = cl.getDeclaredConstructors();

                AccessibleObject.setAccessible(cons, true);

                return cons;

            } catch (SecurityException e) {
                Context.reportWarning(
                        "Could not access constructor of class "
                                + cl.getName()
                                + " due to lack of privileges.");
            }
        }

        return cl.getConstructors();
    }

    @SuppressWarnings("deprecation")
    private Field[] getAccessibleFields(boolean includeProtected, boolean includePrivate) {
        if (includePrivate || includeProtected) {
            try {
                List<Field> fieldsList = new ArrayList<>();

                Class<?> currentClass = cl;

                while (currentClass != null) {
                    Field[] declared = currentClass.getDeclaredFields();

                    for (Field field : declared) {
                        int mod = field.getModifiers();

                        if (includePrivate || isPublic(mod) || isProtected(mod)) {

                            if (!field.isAccessible()) {
                                field.setAccessible(true);
                            }

                            fieldsList.add(field);
                        }
                    }

                    // Interfaces cannot declare instance fields.
                    currentClass = currentClass.getSuperclass();
                }

                return fieldsList.toArray(new Field[0]);

            } catch (SecurityException e) {
                // Fall through to public fields.
            }
        }

        return cl.getFields();
    }

    /**
     * Returns FieldAndMethods wrappers for the currently active namespace.
     *
     * <p>Each wrapper is newly created because it must be bound to the particular Java object.
     */
    Map<String, FieldAndMethods> getFieldAndMethodsObjects(
            Scriptable scope, Object javaObject, boolean isStatic) {

        JavascriptMappingNamespaceProvider provider = JavascriptMappingContext.getProvider();

        boolean official =
                provider != null
                        && provider.getCurrentNamespace() == provider.getOfficialNamespace();

        return getFieldAndMethodsObjects(scope, javaObject, isStatic, official);
    }

    /** Mapping-aware entry point. */
    static JavaMembers lookupClass(
            Scriptable scope, Class<?> dynamicType, Class<?> staticType, boolean includeProtected) {
        JavaMembers members;

        ClassCache cache = ClassCache.get(scope);

        Map<ClassCache.CacheKey, JavaMembers> ct = cache.getClassCacheMap();

        Class<?> cl = dynamicType;

        Object secCtx = getSecurityContext();

        for (; ; ) {
            members = ct.get(new ClassCache.CacheKey(cl, secCtx));

            if (members != null) {
                if (cl != dynamicType) {
                    // Member lookup for the original class failed because
                    // of missing privileges. Cache the fallback result.
                    ct.put(new ClassCache.CacheKey(dynamicType, secCtx), members);
                }

                return members;
            }

            try {
                members = createJavaMembers(cache.getAssociatedScope(), cl, includeProtected);

                break;

            } catch (SecurityException e) {
                // Reflection may fail for objects in restricted-access
                // packages. Try the static interface or superclass.

                if (staticType != null && staticType.isInterface()) {
                    cl = staticType;
                    staticType = null;

                } else {
                    Class<?> parent = cl.getSuperclass();

                    if (parent == null) {
                        if (cl.isInterface()) {
                            parent = ScriptRuntime.ObjectClass;
                        } else {
                            throw e;
                        }
                    }

                    cl = parent;
                }
            }
        }

        if (cache.isCachingEnabled()) {
            ct.put(new ClassCache.CacheKey(cl, secCtx), members);

            if (cl != dynamicType) {
                ct.put(new ClassCache.CacheKey(dynamicType, secCtx), members);
            }
        }

        return members;
    }

    private static JavaMembers createJavaMembers(
            Scriptable scope, Class<?> cl, boolean includeProtected) {

        if (STRICT_REFLECTIVE_ACCESS) {
            return new JavaMembers_jdk11(scope, cl, includeProtected);
        }

        return new JavaMembers(scope, cl, includeProtected);
    }

    private static Object getSecurityContext() {
        Object sec = null;

        SecurityManager sm = System.getSecurityManager();

        if (sm != null) {
            sec = sm.getSecurityContext();

            if (sec instanceof AccessControlContext) {
                try {
                    ((AccessControlContext) sec).checkPermission(allPermission);

                    // If we have allPermission, we do not need to store
                    // the security object in the cache key.
                    return null;

                } catch (SecurityException e) {
                    // Keep the security context in the cache key.
                }
            }
        }

        return sec;
    }

    RuntimeException reportMemberNotFound(String memberName) {
        return Context.reportRuntimeErrorById(
                "msg.java.member.not.found", cl.getName(), memberName);
    }

    Map<String, FieldAndMethods> getFieldAndMethodsObjects(
            Scriptable scope, Object javaObject, boolean isStatic, boolean official) {

        MemberCache cache = official ? officialCache : namedCache;

        Map<String, FieldAndMethods> ht =
                isStatic ? cache.staticFieldAndMethods : cache.fieldAndMethods;

        if (ht == null) {
            return null;
        }

        Map<String, FieldAndMethods> result = new HashMap<>(ht.size());

        for (Map.Entry<String, FieldAndMethods> entry : ht.entrySet()) {
            FieldAndMethods fam = entry.getValue();

            FieldAndMethods famNew = new FieldAndMethods(scope, fam.methods, fam.field);

            famNew.javaObject = javaObject;

            result.put(entry.getKey(), famNew);
        }

        return result;
    }
}
