package com.modelpatchbay.business;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.stereotype.Service;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.spi.ToolProvider;

/** Checks compiled references, including fully qualified names and generated accessors. */
class ArchitectureTest {
    private static final String ROOT = "com.modelpatchbay.business.";
    private static final Map<String, Set<String>> OUTBOUND =
            Map.of(
                    "conversation", Set.of("intent", "faq", "ticket", "handoff", "gateway"),
                    "ticket", Set.of("intent"),
                    "faq", Set.of("intent"),
                    "web", Set.of("gateway"));

    @Test
    void servicesExposeContractsAndDataClassesAvoidRecords() throws Exception {
        for (Class<?> marker : new Class<?>[] {BusinessApplication.class, ArchitectureTest.class}) {
            var root = Path.of(marker.getProtectionDomain().getCodeSource().getLocation().toURI());
            try (var files = Files.walk(root.resolve(ROOT.replace('.', '/')))) {
                for (var file : files.filter(path -> path.toString().endsWith(".class")).toList()) {
                    String name =
                            root.relativize(file)
                                    .toString()
                                    .replace(java.io.File.separatorChar, '.');
                    Class<?> type =
                            Class.forName(
                                    name.substring(0, name.length() - ".class".length()),
                                    false,
                                    marker.getClassLoader());
                    assertThat(type.isRecord()).as(name).isFalse();
                    if (marker != BusinessApplication.class) continue;
                    if (type.isAnnotationPresent(Service.class)) {
                        assertThat(type.getSimpleName()).endsWith("ServiceImpl");
                    }
                    if (type.getSimpleName().endsWith("Service")) {
                        assertThat(type.isInterface()).as(name).isTrue();
                        var impl =
                                Class.forName(
                                        type.getName() + "Impl", false, marker.getClassLoader());
                        assertThat(impl.isAnnotationPresent(Service.class)).as(name).isTrue();
                        assertThat(type.isAssignableFrom(impl)).as(name).isTrue();
                    }
                }
            }
        }
    }

    @Test
    void productionDependenciesFollowModuleBoundaries() throws Exception {
        var output = new StringWriter();
        var writer = new PrintWriter(output);
        var classes = BusinessApplication.class.getProtectionDomain().getCodeSource().getLocation();
        int result =
                ToolProvider.findFirst("jdeps")
                        .orElseThrow()
                        .run(
                                writer,
                                writer,
                                "-verbose:class",
                                "-filter:none",
                                Path.of(classes.toURI()).toString());
        assertThat(result).as(output.toString()).isZero();

        var violations = new ArrayList<String>();
        var graph = new HashMap<String, Set<String>>();
        for (String line : output.toString().lines().toList()) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length < 3 || !parts[0].startsWith(ROOT) || !parts[1].equals("->")) continue;
            String from = packageOf(parts[0]);
            if (parts[0].endsWith("Controller") && !controllerDependencyAllowed(parts[2])) {
                violations.add(line);
            }
            if (parts[2].startsWith("dev.langchain4j.") && !from.split("\\.")[0].equals("faq")) {
                violations.add(line);
            }
            if (parts[2].startsWith("org.apache.lucene.") && !from.equals("faq.search")) {
                violations.add(line);
            }
            if (!parts[2].startsWith(ROOT)) continue;
            String to = packageOf(parts[2]);
            if (!allowed(from, to)) violations.add(line);
            if (!from.equals(to)) graph.computeIfAbsent(from, k -> new HashSet<>()).add(to);
        }
        assertThat(graph).containsKey("conversation.application");
        assertThat(violations).isEmpty();
        assertThat(cyclic(graph)).isFalse();
    }

    private static boolean controllerDependencyAllowed(String type) {
        return !type.endsWith("ServiceImpl")
                && !type.startsWith("org.springframework.jdbc.")
                && !type.contains(".persistence.")
                && !type.startsWith("com.baomidou.mybatisplus.");
    }

    private static String packageOf(String type) {
        return type.substring(ROOT.length()).replaceFirst("[^.]+$", "").replaceFirst("\\.$", "");
    }

    private static boolean allowed(String from, String to) {
        String owner = from.split("\\.")[0];
        String target = to.split("\\.")[0];
        if (to.endsWith(".persistence")
                && (!owner.equals(target)
                        || !(from.equals(owner) || from.endsWith(".application")))) {
            return false;
        }
        if (to.endsWith(".web") && !to.equals("shared.web") && !from.equals(to)) return false;
        if (from.endsWith(".model")
                && (to.endsWith(".application") || to.endsWith(".persistence"))) {
            return false;
        }
        return owner.equals(target)
                || target.equals("shared")
                || owner.equals("config")
                || OUTBOUND.getOrDefault(owner, Set.of()).contains(target);
    }

    private static boolean cyclic(Map<String, Set<String>> graph) {
        var pending = new HashSet<>(graph.keySet());
        while (!pending.isEmpty()) {
            var leaves =
                    pending.stream()
                            .filter(node -> graph.get(node).stream().noneMatch(pending::contains))
                            .toList();
            if (leaves.isEmpty()) return true;
            pending.removeAll(leaves);
        }
        return false;
    }

    @Test
    void rejectsReverseEdgesMapperLeaksAndCycles() {
        assertThat(controllerDependencyAllowed(ROOT + "conversation.application.MessageService"))
                .isTrue();
        assertThat(
                        controllerDependencyAllowed(
                                ROOT + "conversation.application.MessageServiceImpl"))
                .isFalse();
        assertThat(controllerDependencyAllowed("org.springframework.jdbc.core.JdbcTemplate"))
                .isFalse();
        assertThat(allowed("conversation.web", "conversation.persistence")).isFalse();
        assertThat(allowed("conversation.contract", "conversation.persistence")).isFalse();
        assertThat(allowed("conversation.application", "ticket.persistence")).isFalse();
        assertThat(allowed("gateway", "conversation.application")).isFalse();
        assertThat(allowed("ticket.model", "ticket.application")).isFalse();
        assertThat(cyclic(Map.of("a", Set.of("b"), "b", Set.of("a")))).isTrue();
    }
}
