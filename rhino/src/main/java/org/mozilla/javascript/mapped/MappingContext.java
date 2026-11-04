package org.mozilla.javascript.mapped;

import java.util.function.Supplier;

public final class MappingContext {

    private static Supplier<MappingNamespaceProvider> providerSupplier;

    private MappingContext() {
    }

    public static void setProviderSupplier(Supplier<MappingNamespaceProvider> supplier) {
        providerSupplier = supplier;
    }

    public static MappingNamespaceProvider getProvider() {
        Supplier<MappingNamespaceProvider> supplier = providerSupplier;
        return supplier != null ? supplier.get() : null;
    }
}