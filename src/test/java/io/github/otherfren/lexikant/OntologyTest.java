// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class OntologyTest {

    static Ontology fixture() {
        return Ontology.load(Path.of("src/test/resources/ontology.yaml"));
    }

    @Test
    void loadsTypesPredicatesAndRules() {
        Ontology o = fixture();
        assertThat(o.types()).containsKeys("concept", "person", "meta");
        assertThat(o.types().get("person").properties()).containsExactlyInAnyOrder("born", "died");
        assertThat(o.predicates().get("is_a").sameType()).isTrue();
        assertThat(o.predicates().get("is_a").transitive()).isTrue();
        assertThat(o.predicates().get("contrasts_with").symmetric()).isTrue();
        assertThat(o.predicates().get("source").locator()).isTrue();
        assertThat(o.predicates().get("source").to()).containsExactly("work");
        assertThat(o.predicates().get("startpunkt").navigation()).isTrue();
        assertThat(o.predicates().get("author").text()).isTrue();
        assertThat(o.predicates().get("held_by").text()).isFalse();
        assertThat(o.plainLink()).isEqualTo("links_to");
        assertThat(o.linkKeys()).containsExactly("title", "alias", "stem");
        assertThat(o.enums().get("status")).contains("draft");
    }

    @Test
    void requiredKeysRespectExceptions() {
        Ontology o = fixture();
        assertThat(o.requiredFor("concept")).contains("type", "topic");
        assertThat(o.requiredFor("meta")).contains("type").doesNotContain("topic");
    }

    @Test
    void allowedKeysCombineRequiredGlobalTypeAndPredicates() {
        Ontology o = fixture();
        assertThat(o.allowsKey("person", "born")).isTrue();
        assertThat(o.allowsKey("concept", "born")).isFalse();
        assertThat(o.allowsKey("concept", "tags")).isTrue();
        assertThat(o.allowsKey("concept", "is_a")).isTrue();
        assertThat(o.allowsKey("concept", "birth")).isFalse();
    }

    @Test
    void refusesBrokenFiles() {
        assertThatThrownBy(() -> Ontology.parse("version: 2\ntypes: {a: {}}\n"))
                .isInstanceOf(Ontology.Invalid.class).hasMessageContaining("version");
        assertThatThrownBy(() -> Ontology.parse("version: 1\n"))
                .isInstanceOf(Ontology.Invalid.class).hasMessageContaining("types");
        assertThatThrownBy(() -> Ontology.parse("version: 1\ntypes: {a: {}}\npredicates: {p: {to: [b]}}\n"))
                .isInstanceOf(Ontology.Invalid.class).hasMessageContaining("b");
        assertThatThrownBy(() -> Ontology.parse("version: 1\ntypes: {a: {}}\nlink_keys: [name]\n"))
                .isInstanceOf(Ontology.Invalid.class).hasMessageContaining("link_keys");
        assertThatThrownBy(() -> Ontology.parse(": : :"))
                .isInstanceOf(Ontology.Invalid.class);
        assertThatThrownBy(() -> Ontology.load(Path.of("does/not/exist.yaml")))
                .isInstanceOf(Ontology.Invalid.class);
    }
}
