package io.configd.common.kms;

import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.LogManager;
import java.util.logging.Logger;

/**
 * Switches a third-party SDK's java.util.logging loggers off, for KMS providers whose SDK can log credentials or
 * key material. Shared by the AWS KMS and Azure Key Vault providers.
 *
 * <p>Three properties of java.util.logging decide what "off" takes:
 * <ul>
 *   <li>a child with a level of its own overrides an OFF parent, so every existing logger under a root that has a
 *       level is set to OFF as well ({@link #silence});</li>
 *   <li>a logger created later is given the level its logging configuration names when it is created (and a
 *       configured parent is created with it), so silencing once is not enough: a provider re-applies this after its
 *       warm-up, and on the worker thread of every operation before anything is signed or sent;</li>
 *   <li>a logger that already exists keeps its level when the SDK later asks for it by name, so the loggers known to
 *       print secrets are created up front ({@code pinned}) and held strongly, which also closes the window for a
 *       logger first created mid-operation.</li>
 * </ul>
 * java.util.logging holds loggers only weakly, and a collected logger forgets its level: every logger set here is held
 * by this instance.
 */
public final class SdkLoggerSilencer {

    private final List<Logger> roots;
    private final List<Logger> pinned;

    /**
     * @param roots  the SDK's root logger names; every logger beneath one is silenced
     * @param pinned loggers known to print secrets (beneath a root or not), created now so that a configured level
     *               cannot reach them on first use
     */
    public SdkLoggerSilencer(List<String> roots, List<String> pinned) {
        this.roots = roots.stream().map(Logger::getLogger).toList();
        this.pinned = pinned.stream().map(Logger::getLogger).toList();
    }

    /** Idempotent and cheap enough to run per operation; never throws for a logging configuration it meets. */
    public void silence() {
        for (Logger l : pinned) {
            l.setLevel(Level.OFF);
        }
        LogManager manager = LogManager.getLogManager();
        List<String> names = Collections.list(manager.getLoggerNames());
        for (Logger root : roots) {
            root.setLevel(Level.OFF);
            String prefix = root.getName() + ".";
            for (String name : names) {
                if (name.startsWith(prefix)) {
                    Logger child = manager.getLogger(name);
                    if (child != null && child.getLevel() != null) {
                        child.setLevel(Level.OFF);
                    }
                }
            }
        }
    }

    /** The root and pinned logger names, for tests and diagnostics. */
    public List<String> names() {
        return java.util.stream.Stream.concat(roots.stream(), pinned.stream()).map(Logger::getName)
                .filter(Objects::nonNull).toList();
    }
}
