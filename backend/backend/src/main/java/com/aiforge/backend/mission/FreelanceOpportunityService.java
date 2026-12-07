package com.aiforge.backend.mission;

import com.aiforge.backend.entity.User;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

/**
 * Truthful user-profile extraction, opportunity deduplication, fraud screening,
 * transparent ranking, and proposal preparation for freelance/internship missions.
 */
@Service
public class FreelanceOpportunityService {

    private static final List<String> FRAUD_KEYWORDS = List.of(
            "registration fee", "upfront fee", "deposit required", "pay to apply",
            "send otp", "share password", "bank login", "gift card",
            "crypto transfer", "telegram only", "whatsapp fee"
    );

    public Map<String, Object> extractTruthfulProfile(User user, Map<String, Object> overrides) {
        Map<String, Object> profile = new LinkedHashMap<>();
        profile.put("name", user != null && user.getName() != null ? user.getName() : "");
        profile.put("email", user != null && user.getEmail() != null ? user.getEmail() : "");

        List<String> skills = normalizeStringList(overrides != null ? overrides.get("skills") : null);
        profile.put("skills", skills);

        Double hourlyRate = parsePositiveDouble(overrides != null ? overrides.get("hourly_rate") : null);
        if (hourlyRate != null) {
            profile.put("hourly_rate", hourlyRate);
        }
        Integer weeklyHours = parsePositiveInt(overrides != null ? overrides.get("weekly_hours") : null);
        if (weeklyHours != null) {
            profile.put("weekly_hours", weeklyHours);
        }
        String timezone = stringVal(overrides != null ? overrides.get("timezone") : null);
        if (!timezone.isEmpty()) {
            profile.put("timezone", timezone);
        }
        String portfolioUrl = stringVal(overrides != null ? overrides.get("portfolio_url") : null);
        if (!portfolioUrl.isEmpty()) {
            profile.put("portfolio_url", portfolioUrl);
        }
        return profile;
    }

    public List<Map<String, Object>> detectMissingProfileQuestions(Map<String, Object> profile, String category) {
        List<Map<String, Object>> missing = new ArrayList<>();
        @SuppressWarnings("unchecked")
        List<String> skills = (List<String>) profile.getOrDefault("skills", List.of());
        if (skills.isEmpty()) {
            missing.add(Map.of(
                    "field", "skills",
                    "question", "Which verified technical skills should I match against opportunities (e.g. Java, Spring Boot, React)?",
                    "required", true
            ));
        }
        if ("freelance".equals(category) && !profile.containsKey("hourly_rate")) {
            missing.add(Map.of(
                    "field", "hourly_rate",
                    "question", "What is your expected hourly rate (USD) for freelance proposals?",
                    "required", true
            ));
        }
        return missing;
    }

    public Map<String, Object> screenOpportunity(Map<String, Object> raw) {
        String title = stringVal(raw.get("job_title"));
        String deliverables = stringVal(raw.get("deliverables"));
        String paymentTerms = stringVal(raw.get("payment_terms"));
        String budgetText = stringVal(raw.get("budget"));
        String combined = (title + " " + deliverables + " " + paymentTerms + " " + budgetText).toLowerCase(Locale.ROOT);

        List<String> fraudFlags = new ArrayList<>();
        for (String kw : FRAUD_KEYWORDS) {
            if (combined.contains(kw)) {
                fraudFlags.add("suspicious_requirement:" + kw);
            }
        }
        if (Boolean.TRUE.equals(raw.get("requires_upfront_payment"))) {
            fraudFlags.add("upfront_payment_required");
        }
        if (Boolean.TRUE.equals(raw.get("requests_credentials"))) {
            fraudFlags.add("requests_sensitive_credentials");
        }
        if (deliverables.isEmpty()) {
            fraudFlags.add("unclear_scope");
        }
        if (paymentTerms.isEmpty() && budgetText.isEmpty()) {
            fraudFlags.add("unclear_payment_terms");
        }

        boolean suspicious = fraudFlags.stream().anyMatch(f ->
                f.startsWith("suspicious_requirement")
                        || "upfront_payment_required".equals(f)
                        || "requests_sensitive_credentials".equals(f)
        );
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("passed", !suspicious);
        out.put("fraud_flags", fraudFlags);
        return out;
    }

    public List<Map<String, Object>> deduplicateScreenAndRank(
            List<Map<String, Object>> candidates,
            Map<String, Object> profile,
            Set<String> alreadyEvaluatedKeys
    ) {
        Set<String> seen = new HashSet<>(alreadyEvaluatedKeys != null ? alreadyEvaluatedKeys : Set.of());
        @SuppressWarnings("unchecked")
        List<String> userSkills = ((List<String>) profile.getOrDefault("skills", List.of()))
                .stream().map(s -> s.toLowerCase(Locale.ROOT)).toList();

        List<Map<String, Object>> ranked = new ArrayList<>();
        for (Map<String, Object> raw : candidates) {
            String platform = stringVal(raw.get("platform"));
            String sourceUrl = stringVal(raw.get("source_url"));
            String title = stringVal(raw.get("job_title"));
            if (title.isEmpty() || sourceUrl.isEmpty()) {
                continue;
            }
            String dedupKey = sha256(platform.toLowerCase(Locale.ROOT) + "|" + sourceUrl + "|" + title.toLowerCase(Locale.ROOT));
            if (seen.contains(dedupKey)) {
                continue;
            }
            seen.add(dedupKey);

            Map<String, Object> screening = screenOpportunity(raw);
            boolean passed = Boolean.TRUE.equals(screening.get("passed"));
            @SuppressWarnings("unchecked")
            List<String> fraudFlags = (List<String>) screening.get("fraud_flags");

            List<String> reqSkills = normalizeStringList(raw.get("required_skills"));
            long matchedCount = reqSkills.stream()
                    .filter(req -> userSkills.stream().anyMatch(us -> us.equalsIgnoreCase(req) || req.toLowerCase(Locale.ROOT).contains(us)))
                    .count();

            double skillScore = reqSkills.isEmpty() ? 0.4 : (double) matchedCount / reqSkills.size();
            double clarityScore = fraudFlags.isEmpty() ? 0.3 : 0.1;
            double matchScore = passed ? Math.round((skillScore * 0.7 + clarityScore) * 100.0) / 100.0 : 0.0;

            List<String> reasons = new ArrayList<>();
            if (!passed) {
                reasons.add("Rejected during fraud/quality screening: " + String.join(", ", fraudFlags));
            } else {
                reasons.add("Matched " + matchedCount + " of " + reqSkills.size() + " required skills.");
                if (fraudFlags.isEmpty()) {
                    reasons.add("Clear deliverables and payment terms.");
                }
            }

            Map<String, Object> enriched = new LinkedHashMap<>(raw);
            enriched.put("dedup_key", dedupKey);
            enriched.put("verified_at", stringVal(raw.get("verified_at")).isEmpty() ? Instant.now().toString() : raw.get("verified_at"));
            enriched.put("suitable", passed && matchScore >= 0.4);
            enriched.put("fraud_flags", fraudFlags);
            enriched.put("match_score", matchScore);
            enriched.put("suitability_reasons", reasons);
            ranked.add(enriched);
        }

        ranked.sort(Comparator.comparingDouble((Map<String, Object> m) -> ((Number) m.get("match_score")).doubleValue()).reversed());
        return ranked;
    }

    public Map<String, Object> prepareTruthfulProposal(Map<String, Object> opportunity, Map<String, Object> profile) {
        String title = stringVal(opportunity.get("job_title"));
        String deliverables = stringVal(opportunity.get("deliverables"));
        @SuppressWarnings("unchecked")
        List<String> userSkills = (List<String>) profile.getOrDefault("skills", List.of());
        Double hourlyRate = parsePositiveDouble(profile.get("hourly_rate"));
        String portfolioUrl = stringVal(profile.get("portfolio_url"));

        StringBuilder sb = new StringBuilder();
        sb.append("Application for ").append(title).append("\n\n");
        sb.append("Confirmed Skills: ").append(String.join(", ", userSkills)).append("\n");
        if (!deliverables.isEmpty()) {
            sb.append("Proposed Approach for Deliverables: ").append(deliverables).append("\n");
        }
        if (hourlyRate != null) {
            sb.append("Confirmed Rate: $").append(hourlyRate).append("/hr\n");
        }
        if (!portfolioUrl.isEmpty()) {
            sb.append("Portfolio: ").append(portfolioUrl).append("\n");
        }

        Map<String, Object> proposal = new LinkedHashMap<>();
        proposal.put("platform", stringVal(opportunity.get("platform")));
        proposal.put("provider_id", stringVal(opportunity.get("provider_id")));
        proposal.put("job_id", stringVal(opportunity.get("job_id")));
        proposal.put("job_title", title);
        proposal.put("client", stringVal(opportunity.get("client_info")));
        proposal.put("source_url", stringVal(opportunity.get("source_url")));
        proposal.put("proposal_text", sb.toString().trim());
        proposal.put("pricing", hourlyRate != null ? ("$" + hourlyRate + "/hr") : stringVal(opportunity.get("budget")));
        proposal.put("attachments", List.of());
        return proposal;
    }

    private static List<String> normalizeStringList(Object raw) {
        if (!(raw instanceof Collection<?> col)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object o : col) {
            if (o != null && !o.toString().trim().isEmpty()) {
                out.add(o.toString().trim());
            }
        }
        return out;
    }

    private static Double parsePositiveDouble(Object val) {
        if (val instanceof Number n && n.doubleValue() > 0) return n.doubleValue();
        if (val instanceof String s && !s.isBlank()) {
            try {
                double d = Double.parseDouble(s.trim());
                return d > 0 ? d : null;
            } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    private static Integer parsePositiveInt(Object val) {
        if (val instanceof Number n && n.intValue() > 0) return n.intValue();
        if (val instanceof String s && !s.isBlank()) {
            try {
                int i = Integer.parseInt(s.trim());
                return i > 0 ? i : null;
            } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    private static String stringVal(Object v) {
        return v == null ? "" : v.toString().trim();
    }

    public static String sha256(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
