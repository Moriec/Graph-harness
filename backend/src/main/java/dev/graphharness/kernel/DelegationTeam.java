package dev.graphharness.kernel;

import java.util.List;
import java.util.Objects;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Permissions and model evidence for an owner-selected two-hop delegation. */
record DelegationTeam(String dispatcherId, String testerId, String dispatcherSessionId, String testerSessionId,
                      String handoff, String verdict, String review, List<String> developerFileRoots) {
    private static final JsonMapper JSON = JsonMapper.builder()
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).build();

    DelegationTeam withHandoff(String text) {
        return new DelegationTeam(dispatcherId, testerId, dispatcherSessionId, testerSessionId, text, null, null, developerFileRoots);
    }

    DelegationTeam withDecision(String text) {
        JsonNode decision;
        try {
            decision = JSON.readTree(Objects.toString(text, ""));
        } catch (RuntimeException malformed) {
            throw invalidReview();
        }
        if (decision == null || !decision.isObject() || !decision.path("verdict").isString()
                || !decision.path("review").isString() || decision.size() != 2) throw invalidReview();
        String vote = decision.get("verdict").stringValue();
        String explanation = decision.get("review").stringValue().strip();
        if (!List.of("PASS", "REVISE").contains(vote) || explanation.isEmpty()) throw invalidReview();
        return new DelegationTeam(dispatcherId, testerId, dispatcherSessionId, testerSessionId, handoff, vote, explanation, developerFileRoots);
    }

    private static KernelProblem invalidReview() {
        return KernelProblem.conflict("invalid_review", "Tester must return PASS or REVISE with an explanation");
    }

    boolean matches(String dispatcher, String tester) {
        return dispatcherId.equals(dispatcher) && testerId.equals(tester);
    }

    static void requireDeveloper(JsonNode developer) {
        if (!route(developer) || !granted(developer, "file_read") || !granted(developer, "file_edit")) {
            throw KernelProblem.conflict("developer_unavailable", "Developer needs a model route, file_read and file_edit");
        }
    }

    static List<String> fileRoots(JsonNode agent) {
        if (!agent.has("fileRoots")) return List.of(".");
        var roots = agent.path("fileRoots");
        if (!roots.isArray()) return List.of();
        return roots.valueStream().filter(JsonNode::isString).map(JsonNode::stringValue)
            .filter(root -> !root.isBlank()).toList();
    }

    static void require(KernelModels.Graph graph, String entry, String dispatcherId, String developerId, String testerId) {
        if (dispatcherId == null || testerId == null || dispatcherId.isBlank() || testerId.isBlank()
                || dispatcherId.equals(testerId) || developerId.equals(dispatcherId) || developerId.equals(testerId)) {
            throw KernelProblem.conflict("team_invalid", "Choose three distinct agents");
        }
        if (!dispatcherId.equals(entry) || !dispatcherId.equals(graph.entryAgentId())) {
            throw KernelProblem.conflict("dispatcher_not_entry", "Dispatcher must be the entry agent of the run and graph");
        }
        var developer = GraphPermissions.agent(graph, developerId);
        requireDeveloper(developer);
        if (fileRoots(developer).isEmpty()) {
            throw KernelProblem.conflict("developer_unavailable", "Developer needs an accessible file root");
        }
        if (!route(GraphPermissions.agent(graph, dispatcherId))) {
            throw KernelProblem.conflict("dispatcher_unavailable", "Dispatcher needs a model route");
        }
        var tester = GraphPermissions.agent(graph, testerId);
        // An arbitrary owner-supplied check can print any file from the checkout.
        if (!route(tester) || !granted(tester, "review") || !granted(tester, "file_read") || !fileRoots(tester).contains(".")) {
            throw KernelProblem.conflict("tester_unavailable", "Tester needs a model route, review and repository-wide file_read");
        }
        if (!GraphPermissions.allows(graph, dispatcherId, developerId, "handoff")
                || !GraphPermissions.allows(graph, developerId, testerId, "handoff")) {
            throw KernelProblem.conflict("handoff_link_revoked", "Current graph must allow both directed handoffs");
        }
    }

    private static boolean route(JsonNode agent) {
        return !agent.path("route").path("connectionId").asString("").isBlank()
            && !agent.path("route").path("model").asString("").isBlank();
    }

    private static boolean granted(JsonNode agent, String permission) {
        var permissions = agent.path("permissions");
        return permissions.isArray() && permissions.valueStream().anyMatch(grant -> grant.isString() && permission.equals(grant.stringValue()));
    }
}
