package id.walt.commons.persistence;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class PersistenceConfigurationCompatibilityTest {
    @Test
    void retainsTheReleasedFourArgumentConstructorAndCopy() {
        var defaults = new PersistenceConfiguration("memory", List.of(), null, null);
        assertNull(defaults.getTls());

        var secure = new PersistenceConfiguration("redis", List.of(), null, null, true);
        var copy = secure.copy("redis-cluster", List.of(), null, null);
        assertEquals("redis-cluster", copy.getType());
        assertEquals(Boolean.TRUE, copy.getTls());
    }
}
