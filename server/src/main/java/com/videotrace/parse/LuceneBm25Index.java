package com.videotrace.parse;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.apache.lucene.analysis.cjk.CJKAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.DoublePoint;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.IntPoint;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.queryparser.classic.QueryParser;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.similarities.BM25Similarity;
import org.apache.lucene.store.ByteBuffersDirectory;

final class LuceneBm25Index implements AutoCloseable {
    private final ByteBuffersDirectory directory = new ByteBuffersDirectory();
    private final CJKAnalyzer analyzer = new CJKAnalyzer();
    private final DirectoryReader reader;
    private final IndexSearcher searcher;

    record Row(int seq, int chapter, double start, double end, String text) {}

    LuceneBm25Index(List<Row> rows, float k1, float b) throws IOException {
        var similarity = new BM25Similarity(k1, b);
        try {
            try (var writer = new IndexWriter(directory, new IndexWriterConfig(analyzer).setSimilarity(similarity))) {
                for (var row : rows) {
                    if (row.text().isBlank()) continue;
                    var doc = new Document();
                    doc.add(new StoredField("seq", row.seq()));
                    doc.add(new IntPoint("chapter", row.chapter()));
                    doc.add(new DoublePoint("start", row.start()));
                    doc.add(new DoublePoint("end", row.end()));
                    doc.add(new TextField("text", row.text(), Field.Store.NO));
                    writer.addDocument(doc);
                }
            }
            reader = DirectoryReader.open(directory);
        } catch (IOException | RuntimeException failure) {
            directory.close();
            analyzer.close();
            throw failure;
        }
        searcher = new IndexSearcher(reader);
        searcher.setSimilarity(similarity);
    }

    List<Integer> search(String question, List<Integer> selected, List<VideoChapter> chapters, int limit) throws Exception {
        var parser = new QueryParser("text", analyzer);
        var query = new BooleanQuery.Builder().add(parser.parse(QueryParser.escape(question)), BooleanClause.Occur.MUST);
        if (!selected.isEmpty()) {
            var windows = new BooleanQuery.Builder();
            for (var chapter : chapters) {
                if (!selected.contains(chapter.index())) continue;
                var covers = new BooleanQuery.Builder()
                        .add(DoublePoint.newRangeQuery("start", Double.NEGATIVE_INFINITY, Math.nextDown(chapter.endSeconds() + 5)), BooleanClause.Occur.FILTER)
                        .add(DoublePoint.newRangeQuery("end", Math.nextUp(chapter.startSeconds() - 5), Double.POSITIVE_INFINITY), BooleanClause.Occur.FILTER);
                windows.add(covers.build(), BooleanClause.Occur.SHOULD);
            }
            query.add(windows.build(), BooleanClause.Occur.FILTER);
        }
        var hits = searcher.search(query.build(), limit);
        var fields = reader.storedFields();
        var result = new ArrayList<Integer>(hits.scoreDocs.length);
        for (var hit : hits.scoreDocs) result.add(fields.document(hit.doc).getField("seq").numericValue().intValue());
        return List.copyOf(result);
    }

    @Override public void close() throws IOException {
        try { reader.close(); }
        finally { directory.close(); analyzer.close(); }
    }
}
