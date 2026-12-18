// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

public final class Ontology {

    public static final class Invalid extends RuntimeException {
        public Invalid(String message) {
            super(message);
        }
    }

    public record Type(String name, String folder, Set<String> properties) {}

    public record Predicate(String name, Set<String> from, Set<String> to, boolean sameType,
                            boolean symmetric, boolean transitive, boolean navigation, boolean locator,
                            boolean text) {}

    record Required(String key, Set<String> except) {}

    private static final Set<String> LINK_KEYS = Set.of("path", "title", "alias", "stem");

    private final List<String> unknown;

    List<String> unknownFields() {
        return unknown;
    }

    private static void checkFields(List<String> unknown, Map<String, Object> fields, String prefix, String... allowed) {
        Set<String> names = Set.of(allowed);
        fields.keySet().stream().filter(k -> !names.contains(k)).forEach(k -> unknown.add(prefix + k));
    }

    private final Map<String, Type> types;
    private final Map<String, Predicate> predicates;
    private final Map<String, List<String>> enums;
    private final List<Required> required;
    private final Set<String> properties;
    final String digest;
    private final String plainLink;
    private final List<String> linkKeys;

    private Ontology(Map<String, Type> types, Map<String, Predicate> predicates, Map<String, List<String>> enums,
                     List<Required> required, Set<String> properties, String plainLink, List<String> linkKeys, List<String> unknown, String text) {
        this.digest = VaultReader.digest(text.getBytes(StandardCharsets.UTF_8));
        this.unknown = List.copyOf(unknown);
        this.types = types;
        this.predicates = predicates;
        this.enums = enums;
        this.required = required;
        this.properties = properties;
        this.plainLink = plainLink;
        this.linkKeys = linkKeys;
    }

    public static Ontology load(Path file) {
        String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new Invalid("cannot read (" + e.getClass().getSimpleName() + ")");
        }
        return parse(text);
    }

    public static Ontology parse(String text) {
        Object root;
        try {
            LoaderOptions options = new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            root = new Yaml(new SafeConstructor(options)).load(text);
        } catch (YAMLException e) {
            throw new Invalid("ontology is not valid YAML: " + e.getMessage().lines().findFirst().orElse(""));
        }
        Map<String, Object> m = map(root, "ontology");
        if (!"1".equals(String.valueOf(m.get("version")))) {
            throw new Invalid("ontology version must be 1, got " + m.get("version"));
        }
        if (!(m.get("types") instanceof Map<?, ?> t) || t.isEmpty()) {
            throw new Invalid("ontology declares no types");
        }

        List<String> unknown = new ArrayList<>();
        checkFields(unknown, m, "", "version", "required", "types", "predicates", "enums", "properties", "plain_link", "link_keys");
        Map<String, Type> types = new LinkedHashMap<>();
        map(m.get("types"), "types").forEach((name, v) -> {
            Map<String, Object> d = v == null ? Map.of() : map(v, "type " + name);
            checkFields(unknown, d, "types." + name + ".", "folder", "properties");
            if (d.containsKey("folder") && !(d.get("folder") instanceof String)) {
                throw new Invalid("type " + name + " folder must be a string");
            }
            types.put(name, new Type(name, d.get("folder") == null ? "" : String.valueOf(d.get("folder")),
                    strings(d.get("properties"), "type " + name + " properties")));
        });

        Map<String, Predicate> predicates = new LinkedHashMap<>();
        if (m.get("predicates") != null) {
            map(m.get("predicates"), "predicates").forEach((name, v) -> {
                Map<String, Object> d = v == null ? Map.of() : map(v, "predicate " + name);
                checkFields(unknown, d, "predicates." + name + ".", "from", "to", "same_type", "symmetric",
                        "transitive", "navigation", "locator", "text");
                Set<String> from = strings(d.get("from"), "predicate " + name + " from");
                Set<String> to = strings(d.get("to"), "predicate " + name + " to");
                for (String t2 : union(from, to)) {
                    if (!types.containsKey(t2)) {
                        throw new Invalid("predicate " + name + " names undeclared type " + t2);
                    }
                }
                predicates.put(name, new Predicate(name, from, to, flag(d, "same_type"), flag(d, "symmetric"),
                        flag(d, "transitive"), flag(d, "navigation"), flag(d, "locator"), flag(d, "text")));
            });
        }

        Map<String, List<String>> enums = new LinkedHashMap<>();
        if (m.get("enums") != null) {
            map(m.get("enums"), "enums").forEach((k, v) -> enums.put(k, List.copyOf(strings(v, "enum " + k))));
        }

        List<Required> required = new ArrayList<>();
        if (m.get("required") != null) {
            if (!(m.get("required") instanceof List<?> list)) {
                throw new Invalid("required must be a list");
            }
            for (Object e : list) {
                if (e instanceof Map<?, ?>) {
                    Map<String, Object> d = map(e, "required entry");
                    checkFields(unknown, d, "required.", "key", "except");
                    if (!(d.get("key") instanceof String)) {
                        throw new Invalid("required entry without key: " + e);
                    }
                    required.add(new Required(String.valueOf(d.get("key")), strings(d.get("except"), "required except")));
                } else if (e instanceof String key) {
                    required.add(new Required(key, Set.of()));
                } else {
                    throw new Invalid("required entries must be names or mappings");
                }
            }
        }

        List<String> linkKeys = m.get("link_keys") == null
                ? List.of("title", "alias", "stem")
                : List.copyOf(strings(m.get("link_keys"), "link_keys"));
        for (String k : linkKeys) {
            if (!LINK_KEYS.contains(k)) {
                throw new Invalid("link_keys allows path, title, alias, stem; got " + k);
            }
        }
        if (m.containsKey("plain_link") && !(m.get("plain_link") instanceof String)) {
            throw new Invalid("plain_link must be a string");
        }
        String plainLink = m.get("plain_link") == null ? "links_to" : String.valueOf(m.get("plain_link"));

        return new Ontology(Collections.unmodifiableMap(types), Collections.unmodifiableMap(predicates),
                Collections.unmodifiableMap(enums), List.copyOf(required),
                strings(m.get("properties"), "properties"), plainLink, linkKeys, unknown, text);
    }

    public Map<String, Type> types() {
        return types;
    }

    public Map<String, Predicate> predicates() {
        return predicates;
    }

    // null unless predicates are declared and none sets a flag: loads fine but loses locators and text values
    public String warning() {
        if (predicates.isEmpty() || predicates.values().stream().anyMatch(p -> p.sameType() || p.symmetric()
                || p.transitive() || p.navigation() || p.locator() || p.text())) {
            return null;
        }
        return "no predicate sets same_type, symmetric, transitive, navigation, locator or text";
    }

    public Map<String, List<String>> enums() {
        return enums;
    }

    public String plainLink() {
        return plainLink;
    }

    public List<String> linkKeys() {
        return linkKeys;
    }

    public List<String> requiredFor(String type) {
        return required.stream().filter(r -> !r.except().contains(type)).map(Required::key).distinct().toList();
    }

    public boolean allowsKey(String type, String key) {
        if (properties.contains(key) || predicates.containsKey(key) || requiredFor(type).contains(key)) {
            return true;
        }
        Type t = types.get(type);
        return t != null && t.properties().contains(key);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o, String what) {
        if (!(o instanceof Map<?, ?> raw)) {
            throw new Invalid(what + " must be a mapping");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        ((Map<Object, Object>) raw).forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    private static Set<String> strings(Object o, String what) {
        if (o == null) {
            return Set.of();
        }
        if (!(o instanceof List<?> list)) {
            throw new Invalid(what + " must be a list");
        }
        Set<String> out = new LinkedHashSet<>();
        for (Object e : list) {
            if (e instanceof Map<?, ?> || e instanceof List<?>) {
                throw new Invalid(what + " must be a list of names");
            }
            out.add(String.valueOf(e));
        }
        return Collections.unmodifiableSet(out);
    }

    private static boolean flag(Map<String, Object> d, String key) {
        if (d.containsKey(key) && !(d.get(key) instanceof Boolean)) {
            throw new Invalid(key + " must be a boolean");
        }
        return Boolean.TRUE.equals(d.get(key));
    }

    private static Set<String> union(Set<String> a, Set<String> b) {
        Set<String> s = new LinkedHashSet<>(a);
        s.addAll(b);
        return s;
    }
}
