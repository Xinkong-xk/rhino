package org.mozilla.javascript.mapped;

import java.util.function.Supplier;

public final class JavascriptMappingContext {

    private static Supplier<JavascriptMappingNamespaceProvider> providerSupplier;

    private JavascriptMappingContext() {}

    public static void setProviderSupplier(Supplier<JavascriptMappingNamespaceProvider> supplier) {
        providerSupplier = supplier;
    }

    public static JavascriptMappingNamespaceProvider getProvider() {
        Supplier<JavascriptMappingNamespaceProvider> supplier = providerSupplier;
        return supplier != null ? supplier.get() : null;
    }
}
