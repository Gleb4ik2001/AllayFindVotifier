package net.allayfind;

import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;

/**
 * Выполняет код в основном потоке сервера.
 *
 * В Folia основного потока нет: команды консоли выполняет глобальный регион, а обычный
 * планировщик Bukkit бросает исключение. API Folia вызывается через рефлексию, потому что
 * плагин собирается с самым старым поддерживаемым API.
 */
final class MainThread {
    private final Plugin plugin;
    private final Object globalRegion;
    private final Method execute;

    MainThread(Plugin plugin) {
        this.plugin = plugin;
        if (!isFolia()) {
            globalRegion = null;
            execute = null;
            return;
        }
        try {
            globalRegion = Bukkit.class.getMethod("getGlobalRegionScheduler").invoke(null);
            execute = Class.forName("io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler")
                    .getMethod("execute", Plugin.class, Runnable.class);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Folia scheduler is not available", error);
        }
    }

    private static boolean isFolia() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            return true;
        } catch (ClassNotFoundException error) {
            return false;
        }
    }

    void run(Runnable action) {
        if (globalRegion == null) {
            Bukkit.getScheduler().runTask(plugin, action);
            return;
        }
        try {
            execute.invoke(globalRegion, plugin, action);
        } catch (InvocationTargetException error) {
            if (error.getCause() instanceof RuntimeException) throw (RuntimeException) error.getCause();
            throw new IllegalStateException(error.getCause());
        } catch (IllegalAccessException error) {
            throw new IllegalStateException(error);
        }
    }

    <T> Future<T> call(Callable<T> action) {
        FutureTask<T> task = new FutureTask<>(action);
        run(task);
        return task;
    }
}
