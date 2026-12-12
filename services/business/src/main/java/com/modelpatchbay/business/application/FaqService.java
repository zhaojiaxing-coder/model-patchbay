package com.modelpatchbay.business.application;

import com.modelpatchbay.business.domain.faq.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.springframework.stereotype.Service;

@Service
public class FaqService {

    private final List<FaqEntry> entries = List.of(
            new FaqEntry("faq-refund-policy", "退款政策", "符合条件可在购买后 7 天内申请退款。"),
            new FaqEntry("faq-invoice", "开发票", "订单完成后可在订单详情页申请开具发票。"),
            new FaqEntry("faq-renew", "自动续费", "可在设置-订阅管理中关闭自动续费。")
    );

    public List<FaqHit> search(String text, int limit) {
        List<FaqHit> hits = new ArrayList<>();
        for (FaqEntry entry : entries) {
            int score = score(text, entry);
            if (score > 0) {
                hits.add(new FaqHit(entry, score));
            }
        }
        hits.sort(Comparator.comparingInt(FaqHit::getScore).reversed());
        return hits.subList(0, Math.min(limit, hits.size()));
    }

    public String context(String text) {
        List<FaqHit> hits = search(text, 3);
        if (hits.isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder("可参考的 FAQ：\n");
        for (FaqHit hit : hits) {
            builder.append("- ")
                    .append(hit.getEntry().getQuestion())
                    .append("：")
                    .append(hit.getEntry().getAnswer())
                    .append("\n");
        }
        return builder.toString();
    }

    private int score(String text, FaqEntry entry) {
        int score = 0;
        for (String token : entry.getQuestion().split("[、，, ]+")) {
            if (!token.isBlank() && text.contains(token)) {
                score++;
            }
        }
        return score;
    }
}
