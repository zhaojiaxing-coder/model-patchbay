package com.modelpatchbay.business.faq;

import com.modelpatchbay.business.faq.model.FaqEvidence;
import com.modelpatchbay.business.faq.model.FaqHit;

import java.io.*;
import java.util.*;

public interface FaqService extends AutoCloseable {
    List<FaqHit> search(String text, int limit);

    List<FaqHit> keywordSearch(String text, int limit);

    FaqEvidence retrieve(String text);

    void close() throws IOException;
}
