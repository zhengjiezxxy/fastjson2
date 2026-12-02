package com.alibaba.fastjson2.writer;

import com.alibaba.fastjson2.util.DynamicClassLoader;
import com.alibaba.fastjson2.util.JDKUtils;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ObjectWriterCreatorAsmDispatch dispatches ObjectWriter creation based on the target class's ClassLoader.
 * <p>
 * This class addresses the issue where classes loaded by different ClassLoaders cannot share
 * the same ASM-generated ObjectWriter class, because the ASM class references types from a specific
 * ClassLoader. The dispatch creator maintains a map of ClassLoader → ObjectWriterCreator instances,
 * ensuring that ObjectWriters are always created with a DynamicClassLoader that can see the target class.
 * </p>
 *
 * <h3>Dispatch Logic</h3>
 * <ol>
 *   <li>If the default {@link ObjectWriterCreatorASM}'s ClassLoader can find the target class,
 *       use the default creator directly.</li>
 *   <li>Otherwise, create or retrieve a per-ClassLoader creator from the internal cache.</li>
 * </ol>
 *
 * <h3>External Cleanup</h3>
 * Use {@link #cleanup(ClassLoader)} to release cached creators for a specific ClassLoader,
 * useful in container environments where ClassLoaders are hot-swapped.
 *
 * @since 2.0.xx
 */
public class ObjectWriterCreatorAsmDispatch
        extends ObjectWriterCreator {

    /** Singleton instance, lazily initialized to avoid early classloading issues. */
    static final AtomicBoolean initGuard = new AtomicBoolean();
    static ObjectWriterCreatorAsmDispatch INSTANCE;

    /** Default ASM creator, used when the target class is visible from the default DynamicClassLoader. */
    protected final ObjectWriterCreatorASM defaultCreator;

    /** Cached creators per external ClassLoader. */
    protected final Map<ClassLoader, ObjectWriterCreatorASM> creatorCache = new ConcurrentHashMap<>();

    /** Internal DynamicClassLoader instances created for each external ClassLoader. */
    protected final Map<ClassLoader, DynamicClassLoader> classLoaderCache = new ConcurrentHashMap<>();

    private ObjectWriterCreatorAsmDispatch() {
        this.defaultCreator = ObjectWriterCreatorASM.INSTANCE;
    }

    /**
     * Returns the singleton instance.
     *
     * @return the singleton ObjectWriterCreatorAsmDispatch, or null if ASM is not available
     */
    public static ObjectWriterCreatorAsmDispatch getInstance() {
        if (!initGuard.compareAndSet(false, true)) {
            return INSTANCE;
        }
        if (JDKUtils.ANDROID || JDKUtils.GRAAL) {
            return null;
        }
        try {
            INSTANCE = new ObjectWriterCreatorAsmDispatch();
        } catch (Throwable e) {
            INSTANCE = null;
        }
        return INSTANCE;
    }

    /**
     * Clears all cached creators. Intended for tests or shutdown hooks.
     */
    public static void resetInstance() {
        if (INSTANCE != null) {
            INSTANCE.cleanupAll();
        }
        initGuard.set(false);
        INSTANCE = null;
    }

    /**
     * Clears cached creators for the specified ClassLoader.
     *
     * @param classLoader the ClassLoader whose cached creator should be removed;
     *                    if null, all cached creators are removed
     */
    public void cleanup(ClassLoader classLoader) {
        if (classLoader == null) {
            creatorCache.clear();
            classLoaderCache.clear();
        } else {
            creatorCache.remove(classLoader);
            classLoaderCache.remove(classLoader);
        }
    }

    /**
     * Removes all cached creators and ClassLoaders.
     */
    public void cleanupAll() {
        creatorCache.clear();
        classLoaderCache.clear();
    }

    /**
     * Returns the number of cached creators.
     *
     * @return number of cached per-ClassLoader creators
     */
    public int getCachedCreatorCount() {
        return creatorCache.size();
    }

    /**
     * Resolves the creator to use for the given target class.
     *
     * @param targetClass the target class to create a writer for
     * @return the appropriate ObjectWriterCreator (never null for known types)
     */
    protected ObjectWriterCreator resolveCreator(Class targetClass) {
        if (targetClass == null) {
            return defaultCreator;
        }

        ClassLoader targetCL = targetClass.getClassLoader();

        // Bootstrap or extension classloader — always visible from default DynamicClassLoader's parent chain
        if (targetCL == null) {
            return defaultCreator;
        }

        // Check if default DynamicClassLoader can find this class
        DynamicClassLoader defaultDCL = defaultCreator.classLoader;
        if (!defaultDCL.isExternalClass(targetClass)) {
            return defaultCreator;
        }

        // Need a per-ClassLoader creator
        return creatorCache.computeIfAbsent(targetCL, cl -> {
            DynamicClassLoader dcl = new DynamicClassLoader(cl);
            classLoaderCache.put(cl, dcl);
            return new ObjectWriterCreatorASM(dcl);
        });
    }

    @Override
    public ObjectWriter createObjectWriter(
            final Class objectClass,
            final long features,
            final ObjectWriterProvider provider
    ) {
        ObjectWriterCreator delegate = resolveCreator(objectClass);

        if (delegate == defaultCreator) {
            // Target class is visible from default DynamicClassLoader — use default ASM creator
            return defaultCreator.createObjectWriter(objectClass, features, provider);
        }

        // Use the per-ClassLoader creator for external ClassLoaders
        try {
            return delegate.createObjectWriter(objectClass, features, provider);
        } catch (Throwable t) {
            // If per-ClassLoader creator fails, fall back to default
            return defaultCreator.createObjectWriter(objectClass, features, provider);
        }
    }
}
