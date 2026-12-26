package dev.spectralgi;

import dev.spectralgi.api.SpectralIntegrator;
import java.util.List;
import java.util.ServiceLoader;
import java.util.TreeMap;

/** Only installed code registers here. No class names or paths from a scene or a queue file. */
final class IntegratorProviders {
    private IntegratorProviders() {}
    record Entry(String id, String revision, SpectralIntegrator provider) {}
    private static final TreeMap<String, Entry> entries = new TreeMap<>();

    static synchronized void register(String owner, SpectralIntegrator provider) {
        String id = provider.id(), version = provider.revision();
        if (id == null || !id.matches("[a-z][a-z0-9_-]{0,63}:[a-z0-9_.-]{1,64}") ||
                (owner != null && !id.startsWith(owner + ":")))
            throw new IllegalArgumentException("Invalid integrator ID for " + owner + ": " + id);
        if (version == null || !version.matches("[a-zA-Z0-9_+.-]{1,128}"))
            throw new IllegalArgumentException("Invalid integrator revision for " + id);
        if (entries.putIfAbsent(id, new Entry(id, version, provider)) != null)
            throw new IllegalArgumentException("Duplicate spectral integrator " + id);
    }

    /** Service discovery is opt-in, even if the classpath contains providers. */
    static synchronized void loadHeadless(String requested) {
        if (entries.containsKey(requested)) return;
        for (SpectralIntegrator provider : ServiceLoader.load(SpectralIntegrator.class))
            if (requested.equals(provider.id())) register(null, provider);
        require(requested);
    }

    static synchronized Entry require(String id) {
        Entry e = entries.get(id);
        if (e == null) throw new IllegalStateException("Spectral integrator unavailable: " + id);
        return e;
    }

    static void validate(OfflineSettings settings) throws java.io.IOException {
        var provider = require(settings.provider).provider();
        if (settings.lens.enabled() && !provider.supportsLens())
            throw new java.io.IOException(settings.provider + " does not support a finite aperture");
        settings.rayOptions();
    }

    static synchronized List<String> names() { return List.copyOf(entries.keySet()); }
}
