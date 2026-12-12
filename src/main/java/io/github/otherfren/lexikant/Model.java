// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import java.util.List;
import java.util.Map;

public final class Model {

    private Model() {}

    public record Section(int ord, String heading, String text) {}

    // predicate null = plain link
    public record Link(String predicate, String target, String trailing, int section) {}

    public record Page(String path, String stem, Map<String, Object> frontMatter, String content,
                       List<Section> sections, List<Link> links, List<String> problems) {}

    public record Node(String path, String stem, String type, String title, String summary, String lang,
                       List<String> aliases, List<String> tags, Map<String, List<String>> props,
                       String content, List<Section> sections) {}

    public record Edge(String src, String dst, String predicate, String locator, int section, boolean header) {}

    public record Finding(String kind, String path, String detail) {}

    public record Graph(List<Node> nodes, List<Edge> edges, List<Finding> findings) {}
}
