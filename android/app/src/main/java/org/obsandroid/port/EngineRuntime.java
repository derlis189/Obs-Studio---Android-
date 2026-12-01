package org.obsandroid.port;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class EngineRuntime {
    static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
    private EngineRuntime() {}
}
