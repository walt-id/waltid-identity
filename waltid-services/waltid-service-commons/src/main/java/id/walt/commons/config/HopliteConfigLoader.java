package id.walt.commons.config;

import com.sksamuel.hoplite.ClasspathResourceLoader;
import com.sksamuel.hoplite.ConfigFailure;
import com.sksamuel.hoplite.ConfigLoader;
import kotlin.reflect.KClass;

import java.util.List;
import java.util.function.Consumer;

// Hoplite 2.9 exposes structured root loading for a runtime KClass through its @PublishedApi JVM methods.
// Keep the same single decode, failure callbacks and exception as loadConfigOrThrow.
final class HopliteConfigLoader {
    private HopliteConfigLoader() {}

    static <T> T load(ConfigLoader loader, KClass<T> type, Consumer<ConfigFailure> onFailure) {
        var resources = ClasspathResourceLoader.Companion.toClasspathResourceLoader(ConfigLoader.Companion.class);
        var result = loader.loadConfig(type, List.of(), List.of(), resources);
        if (result.isInvalid()) {
            onFailure.accept(result.getInvalidUnsafe());
        }
        return loader.returnOrThrow(result);
    }
}
