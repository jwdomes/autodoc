package com.example.autodoc.test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ScenarioTest {

    @TempDir
    Path dir;

    @BeforeEach
    void scenarios() throws Exception {
        write("a", "");
        write("b", "");
        write("c", "\"properties\": {\"pricing.use-new\": \"true\"},");
    }

    @Test
    void noSelectionListsEveryScenarioForTheProperties() throws Exception {
        assertThat(Scenario.names(dir, Map.of(), "")).containsExactly("a", "b");
        assertThat(Scenario.names(dir, Map.of("pricing.use-new", "true"), "")).containsExactly("c");
    }

    @Test
    void selectionNarrowsToTheNamedScenarios() throws Exception {
        assertThat(Scenario.names(dir, Map.of(), "b")).containsExactly("b");
        assertThat(Scenario.names(dir, Map.of(), " a , c ")).containsExactly("a");
        assertThat(Scenario.names(dir, Map.of("pricing.use-new", "true"), "a,c")).containsExactly("c");
    }

    @Test
    void selectionOfAnUnknownScenarioFails() {
        assertThatThrownBy(() -> Scenario.names(dir, Map.of(), "a,typo"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("[typo]");
    }

    private void write(String name, String properties) throws Exception {
        Files.writeString(dir.resolve(name + ".json"), """
                {"description": "%s", "method": "GET", "path": "/", "request": {}, %s "expectedStatus": 200}
                """.formatted(name, properties));
    }
}
