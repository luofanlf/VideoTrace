package com.videotrace.parse;

record ContextStats(int chars, int outlineChars, int historyChars, int summaryChars,
                    int currentRows, int previousRows, RetrievalRoute route, int estimatedTokens) {}
