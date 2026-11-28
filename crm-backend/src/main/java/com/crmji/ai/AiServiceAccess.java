package com.crmji.ai;

import java.util.List;
import java.util.Map;

/** Exposes two pure functions of {@link AiService} to unit tests in another package. */
public final class AiServiceAccess {
    private AiServiceAccess() {}
    public static List<Map<String, Object>> parse(String modelText) { return AiService.parseActions(modelText); }
    public static double auc(List<Integer> pos, List<Integer> neg) { return AiService.auc(pos, neg); }
}
