package com.modelpatchbay.business.faq.search;

import com.modelpatchbay.business.faq.model.FaqEntry;
import com.modelpatchbay.business.faq.model.FaqHit;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.text.Normalizer;
import java.util.*;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.cn.smart.SmartChineseAnalyzer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.document.*;
import org.apache.lucene.index.*;
import org.apache.lucene.search.*;
import org.apache.lucene.search.similarities.BM25Similarity;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.util.IOUtils;

/** Immutable local full-text index. No query parser, disk index or network calls. */
public final class LuceneFaqIndex implements FaqRetriever {
    private static final Set<String> GENERIC = Set.of(
            "你好", "请问", "怎么", "如何", "什么", "为什么", "是否", "可以", "能否", "帮", "我", "的", "了",
            "吗", "呢", "在", "是", "有", "和", "与", "及", "要", "想", "一下", "看看", "处理", "问题", "多少", "钱");
    private final Analyzer analyzer = new SmartChineseAnalyzer();
    private final ByteBuffersDirectory directory = new ByteBuffersDirectory();
    private final DirectoryReader reader;
    private final IndexSearcher searcher;
    private final List<FaqEntry> entries;
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private boolean closed;

    public LuceneFaqIndex(List<FaqEntry> source) {
        entries = source.stream().sorted(Comparator.comparing(FaqEntry::getId)).toList();
        try {
            var config = new IndexWriterConfig(analyzer).setSimilarity(new BM25Similarity());
            try (var writer = new IndexWriter(directory, config)) {
                for (int i = 0; i < entries.size(); i++) {
                    var entry = entries.get(i);
                    var document = new Document();
                    document.add(new StoredField("entry", i));
                    document.add(new TextField("title", normalize(entry.getQuestion()), Field.Store.NO));
                    document.add(new TextField("keywords", normalize(entry.getKeywords().replace('|', ' ')), Field.Store.NO));
                    document.add(new TextField("body", normalize(entry.getAnswer()), Field.Store.NO));
                    writer.addDocument(document);
                }
            }
            reader = DirectoryReader.open(directory);
            searcher = new IndexSearcher(reader);
            searcher.setSimilarity(new BM25Similarity());
        } catch (IOException | RuntimeException exception) {
            IOUtils.closeWhileHandlingException(analyzer, directory);
            throw new IllegalStateException("Cannot build FAQ index", exception);
        }
    }

    @Override
    public List<FaqHit> search(String text, int limit) {
        lifecycle.readLock().lock();
        try {
            if (closed) throw new IllegalStateException("FAQ index closed");
            if (text == null || text.isBlank() || limit <= 0) return List.of();
            List<String> terms = terms(text);
            if (terms.isEmpty()) return List.of();
            var query = new BooleanQuery.Builder();
            for (String term : terms) {
                Query acrossFields = new DisjunctionMaxQuery(List.of(
                        new BoostQuery(new TermQuery(new Term("title", term)), 3f),
                        new BoostQuery(new TermQuery(new Term("keywords", term)), 2f),
                        new TermQuery(new Term("body", term))), 0.1f);
                query.add(acrossFields, BooleanClause.Occur.SHOULD);
            }
            query.setMinimumNumberShouldMatch(Math.max(1, (terms.size() + 1) / 2));
            // IDs were indexed in sorted order, so equal scores have deterministic tie order.
            var hits = searcher.search(query.build(), Math.min(limit, 3));
            var stored = searcher.storedFields();
            List<FaqHit> result = new ArrayList<>();
            for (var hit : hits.scoreDocs) {
                int index = stored.document(hit.doc).getField("entry").numericValue().intValue();
                result.add(new FaqHit(entries.get(index), hit.score));
            }
            return List.copyOf(result);
        } catch (IOException exception) {
            throw new UncheckedIOException("Cannot search FAQ index", exception);
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    private List<String> terms(String text) throws IOException {
        var result = new LinkedHashSet<String>();
        // Bound analyzer work and clause count independently of caller input length.
        String input = normalize(text.substring(0, Math.min(text.length(), 4096)));
        try (var stream = analyzer.tokenStream("body", input)) {
            var term = stream.addAttribute(CharTermAttribute.class);
            stream.reset();
            while (stream.incrementToken() && result.size() < 32) {
                String token = term.toString();
                if (!GENERIC.contains(token) && token.codePoints().anyMatch(Character::isLetter)) result.add(token);
            }
            stream.end();
        }
        return List.copyOf(result);
    }

    private static String normalize(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    @Override
    public void close() throws IOException {
        lifecycle.writeLock().lock();
        try {
            if (!closed) {
                closed = true;
                IOUtils.close(reader, analyzer, directory);
            }
        } finally {
            lifecycle.writeLock().unlock();
        }
    }
}
