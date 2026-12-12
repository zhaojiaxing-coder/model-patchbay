package com.modelpatchbay.business.faq.search;

import com.modelpatchbay.business.faq.model.FaqHit;
import java.io.Closeable;
import java.util.List;

public interface FaqRetriever extends Closeable {
    List<FaqHit> search(String text, int limit);
}
