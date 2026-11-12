package org.mozilla.javascript;

import org.mozilla.javascript.mapped.JavascriptMappingContext;
import org.mozilla.javascript.mapped.JavascriptMappingNamespaceProvider;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * This class reflects Java packages into the JavaScript environment.
 * <p>
 * Java class lookup supports Mapping Namespace resolution.
 * Positive and negative caches are isolated by Namespace.
 */
public class NativeJavaPackage extends ScriptableObject {

    private static final long serialVersionUID = 7445054382212031523L;

    private String packageName;

    private transient ClassLoader classLoader;

    /*
     * Original Rhino cache.
     * Used only when Mapping Provider is unavailable.
     */
    private Set<String> negativeCache = null;

    /*
     * Mapping-aware caches.
     *
     * Outer key: Namespace ID
     * Inner key: property name
     */
    private transient Map<Integer, Map<String, Object>> mappedCache;

    private transient Map<Integer, Set<String>> mappedNegativeCache;

    /**
     * 表示该包代理不绑定特定 Mapping Namespace。
     * <p>
     * 仅用于动态根包。
     */
    private static final int DYNAMIC_NAMESPACE = -1;

    /**
     * 创建该包代理时使用的 Mapping Namespace。
     * <p>
     * 普通包固定 Namespace；
     * 动态根包在访问成员时使用当前 Namespace。
     */
    private final int sourceNamespace;

    NativeJavaPackage(boolean internalUsage, String packageName, ClassLoader classLoader) {
        this(internalUsage, packageName, classLoader, DYNAMIC_NAMESPACE);
    }

    NativeJavaPackage(boolean internalUsage, String packageName, ClassLoader classLoader, int sourceNamespace) {
        this.negativeCache = null;
        this.packageName = packageName;
        this.classLoader = classLoader;
        this.sourceNamespace = sourceNamespace;
    }

    public NativeJavaPackage(String packageName, ClassLoader classLoader, int sourceNamespace) {
        this(false, packageName, classLoader, sourceNamespace);
    }

    /**
     * 默认构造的 NativeJavaPackage 作为动态根包。
     */
    @Deprecated
    public NativeJavaPackage(String packageName, ClassLoader classLoader) {
        this(false, packageName, classLoader, DYNAMIC_NAMESPACE);
    }

    @Deprecated
    public NativeJavaPackage(String packageName) {
        this(false, packageName, Context.getCurrentContext().getApplicationClassLoader(), DYNAMIC_NAMESPACE);
    }

    @Override
    public String getClassName() {
        return "JavaPackage";
    }

    @Override
    public boolean has(String id, Scriptable start) {
        return true;
    }

    @Override
    public boolean has(int index, Scriptable start) {
        return false;
    }

    @Override
    public void put(String id, Scriptable start, Object value) {
        // Can't add properties to Java packages. Sorry.
    }

    @Override
    public void put(int index, Scriptable start, Object value) {
        throw Context.reportRuntimeErrorById("msg.pkg.int");
    }

    @Override
    public Object get(String id, Scriptable start) {
        return getPkgProperty(id, start, true);
    }

    @Override
    public Object get(int index, Scriptable start) {
        return NOT_FOUND;
    }

    private int getEffectiveNamespace() {
        if (this.sourceNamespace != DYNAMIC_NAMESPACE) {
            return this.sourceNamespace;
        }

        JavascriptMappingNamespaceProvider provider = getMappingProvider();

        if (provider == null) {
            return DYNAMIC_NAMESPACE;
        }

        int namespace = provider.getCurrentNamespace();

        if (namespace == DYNAMIC_NAMESPACE) {
            throw new IllegalStateException("Invalid Mapping Namespace: " + namespace);
        }

        return namespace;
    }

    /**
     * Set up a name which is known to be a package.
     */
    synchronized NativeJavaPackage forcePackage(String name, Scriptable scope) {
        JavascriptMappingNamespaceProvider provider = getMappingProvider();

        if (provider != null) {
            int namespace = getEffectiveNamespace();

            Map<String, Object> cache = getMappedCache(namespace);

            Object cached = cache.get(name);

            if (cached instanceof NativeJavaPackage) {
                return (NativeJavaPackage) cached;
            }

            /*
             * Do not overwrite an existing Java class or another
             * resolved property in the Namespace-specific cache.
             */
            if (cached != null) {
                return null;
            }

            String newPackage = packageName.length() == 0 ? name : packageName + "." + name;

            NativeJavaPackage pkg = new NativeJavaPackage(true, newPackage, this.classLoader, namespace);

            ScriptRuntime.setObjectProtoAndParent(pkg, scope);

            cache.put(name, pkg);

            // The property is no longer a failed lookup.
            getMappedNegativeCache(namespace).remove(name);

            return pkg;
        }

        /*
         * Original Rhino behavior.
         */
        Object cached = super.get(name, this);

        if (cached instanceof NativeJavaPackage) {
            return (NativeJavaPackage) cached;
        }

        String newPackage = packageName.length() == 0 ? name : packageName + "." + name;

        NativeJavaPackage pkg = new NativeJavaPackage(true, newPackage, classLoader);

        ScriptRuntime.setObjectProtoAndParent(pkg, scope);

        super.put(name, this, pkg);

        return pkg;
    }

    synchronized Object getPkgProperty(String name, Scriptable start, boolean createPkg) {
        JavascriptMappingNamespaceProvider provider = getMappingProvider();

        /*
         * Mapping-aware lookup.
         *
         * Do not use ScriptableObject's original property cache here.
         * Both positive and negative results must be isolated
         * by the current Mapping Namespace.
         */
        if (provider != null) {
            return getMappedPkgProperty(name, start, createPkg, provider);
        }

        /*
         * Original Rhino lookup.
         */
        Object cached = super.get(name, start);

        if (cached != NOT_FOUND) {
            return cached;
        }

        if (negativeCache != null && negativeCache.contains(name)) {
            // Performance optimization: see bug 421071
            return null;
        }

        String className = packageName.length() == 0 ? name : packageName + '.' + name;

        Context cx = Context.getContext();

        ClassShutter shutter = cx.getClassShutter();

        Scriptable newValue = null;

        if (shutter == null || shutter.visibleToScripts(className)) {

            Class<?> cl;

            if (classLoader != null) {
                cl = Kit.classOrNull(classLoader, className);
            } else {
                cl = Kit.classOrNull(className);
            }

            if (cl != null) {
                WrapFactory wrapFactory = cx.getWrapFactory();

                newValue = wrapFactory.wrapJavaClass(cx, getTopLevelScope(this), cl);

                newValue.setPrototype(getPrototype());
            }
        }

        if (newValue == null) {

            if (createPkg) {

                NativeJavaPackage pkg = new NativeJavaPackage(true, className, classLoader);

                ScriptRuntime.setObjectProtoAndParent(pkg, getParentScope());

                newValue = pkg;

            } else {

                if (negativeCache == null) {
                    negativeCache = new HashSet<>();
                }

                negativeCache.add(name);
            }
        }

        if (newValue != null) {
            super.put(name, start, newValue);
        }

        return newValue;
    }

    private Object getMappedPkgProperty(String name, Scriptable start, boolean createPkg, JavascriptMappingNamespaceProvider provider) {
        int namespace = getEffectiveNamespace();

        Map<String, Object> cache = this.getMappedCache(namespace);
        Set<String> negative = this.getMappedNegativeCache(namespace);

        Object cached = cache.get(name);

        if (cached != null) {
            return cached;
        }

        if (negative.contains(name)) {
            return null;
        }

        String className = this.packageName.isEmpty() ? name : this.packageName + "." + name;

        // 使用包代理所属 Namespace，而不是当前执行环境的 Namespace。
        String runtimeClassName = provider.mapClassNameToRuntime(className, namespace);

        Context cx = Context.getContext();
        ClassShutter shutter = cx.getClassShutter();

        Scriptable newValue = null;

        if (shutter == null || shutter.visibleToScripts(runtimeClassName)) {
            Class<?> cl;

            if (this.classLoader != null) {
                cl = Kit.classOrNull(this.classLoader, runtimeClassName);
            } else {
                cl = Kit.classOrNull(runtimeClassName);
            }

            if (cl != null) {
                WrapFactory wrapFactory = cx.getWrapFactory();

                newValue = wrapFactory.wrapJavaClass(cx, getTopLevelScope(this), cl);

                newValue.setPrototype(this.getPrototype());
            }
        }

        if (newValue == null) {
            if (createPkg) {
                NativeJavaPackage pkg = new NativeJavaPackage(true, className, this.classLoader, namespace);

                ScriptRuntime.setObjectProtoAndParent(pkg, this.getParentScope());

                newValue = pkg;
            } else {
                negative.add(name);
            }
        }

        if (newValue != null) {
            cache.put(name, newValue);
        }

        return newValue;
    }

    /**
     * Get the current Mapping Provider.
     */
    private static JavascriptMappingNamespaceProvider getMappingProvider() {
        return JavascriptMappingContext.getProvider();
    }

    /**
     * Get the positive cache for a Namespace.
     */
    private Map<String, Object> getMappedCache(int namespace) {

        if (mappedCache == null) {
            mappedCache = new HashMap<>();
        }

        return mappedCache.computeIfAbsent(namespace, ignored -> new HashMap<>());
    }

    /**
     * Get the negative cache for a Namespace.
     */
    private Set<String> getMappedNegativeCache(int namespace) {

        if (mappedNegativeCache == null) {
            mappedNegativeCache = new HashMap<>();
        }

        return mappedNegativeCache.computeIfAbsent(namespace, ignored -> new HashSet<>());
    }

    @Override
    public Object getDefaultValue(Class<?> ignored) {
        return toString();
    }

    private void readObject(ObjectInputStream in) throws IOException, ClassNotFoundException {

        in.defaultReadObject();

        this.classLoader = Context.getCurrentContext().getApplicationClassLoader();

        this.mappedCache = null;
        this.mappedNegativeCache = null;
    }

    @Override
    public String toString() {
        return "[JavaPackage " + packageName + "]";
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }

        if (!(obj instanceof NativeJavaPackage)) {
            return false;
        }
        NativeJavaPackage other = (NativeJavaPackage) obj;

        return packageName.equals(other.packageName) && classLoader == other.classLoader && sourceNamespace == other.sourceNamespace;
    }

    @Override
    public int hashCode() {
        int result = packageName.hashCode();
        result = 31 * result + System.identityHashCode(classLoader);
        result = 31 * result + sourceNamespace;

        return result;
    }

}
