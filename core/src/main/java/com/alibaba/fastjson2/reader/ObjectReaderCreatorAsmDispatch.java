package com.alibaba.fastjson2.reader;

import com.alibaba.fastjson2.util.DynamicClassLoader;
import com.alibaba.fastjson2.util.JDKUtils;

import java.lang.reflect.Type;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ObjectReaderCreatorAsmDispatch dispatches ObjectReader creation based on the target class's ClassLoader.
 * <p>
 * This class addresses the issue where classes loaded by different ClassLoaders cannot share
 * the same ASM-generated ObjectReader class, because the ASM class references types from a specific
 * ClassLoader. The dispatch creator maintains a map of ClassLoader → ObjectReaderCreatorASM instances,
 * ensuring that ObjectReaders are always created with a DynamicClassLoader that can see the target class.
 * </p>
 *
 * <h3>Dispatch Logic</h3>
 * <ol>
 *   <li>If the default {@link ObjectReaderCreatorASM}'s ClassLoader can find the target class,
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
public class ObjectReaderCreatorAsmDispatch
        extends ObjectReaderCreator {

    /** Singleton instance, lazily initialized to avoid early classloading issues. */
    static final AtomicBoolean initGuard = new AtomicBoolean();
    static ObjectReaderCreatorAsmDispatch INSTANCE;

    /** Default ASM creator, used when the target class is visible from the default DynamicClassLoader. */
    protected final ObjectReaderCreatorASM defaultCreator;

    /** Cached creators per external ClassLoader. */
    protected final Map<ClassLoader, ObjectReaderCreatorASM> creatorCache = new ConcurrentHashMap<>();

    /** Internal DynamicClassLoader instances created for each external ClassLoader. */
    protected final Map<ClassLoader, DynamicClassLoader> classLoaderCache = new ConcurrentHashMap<>();

    private ObjectReaderCreatorAsmDispatch() {
        this.defaultCreator = ObjectReaderCreatorASM.INSTANCE;
    }

    /**
     * Returns the singleton instance.
     *
     * @return the singleton ObjectReaderCreatorAsmDispatch, or null if ASM is not available
     */
    public static ObjectReaderCreatorAsmDispatch getInstance() {
        if (!initGuard.compareAndSet(false, true)) {
            return INSTANCE;
        }
        if (JDKUtils.ANDROID || JDKUtils.GRAAL) {
            return null;
        }
        try {
            INSTANCE = new ObjectReaderCreatorAsmDispatch();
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
     * @param targetClass the target class to create a reader for
     * @return the appropriate ObjectReaderCreator (never null for known types)
     */
    protected ObjectReaderCreator resolveCreator(Class targetClass) {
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
            return new ObjectReaderCreatorASM(dcl);
        });
    }

    @Override
    public <T> ObjectReader<T> createObjectReader(
            Class<T> objectClass,
            Type objectType,
            boolean fieldBased,
            ObjectReaderProvider provider
    ) {
        ObjectReaderCreator delegate = resolveCreator(objectClass);

        if (delegate == defaultCreator) {
            // Target class is visible from default DynamicClassLoader — use default ASM creator
            return defaultCreator.createObjectReader(objectClass, objectType, fieldBased, provider);
        }

        // Use the per-ClassLoader creator for external ClassLoaders
        try {
            return delegate.createObjectReader(objectClass, objectType, fieldBased, provider);
        } catch (Throwable t) {
            // If per-ClassLoader creator fails, fall back to default
            return defaultCreator.createObjectReader(objectClass, objectType, fieldBased, provider);
        }
    }
}
