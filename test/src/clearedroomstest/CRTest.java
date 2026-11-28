package clearedroomstest;

import java.lang.reflect.Method;

import me.zed_0xff.zombie_buddy.Exposer;
import se.krka.kahlua.vm.KahluaTable;
import zombie.Lua.LuaManager;
import zombie.characters.IsoZombie;
import zombie.iso.IsoDirections;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoWorld;
import zombie.iso.areas.isoregion.IsoRegions;
import zombie.iso.areas.isoregion.regions.IWorldRegion;
import zombie.iso.areas.isoregion.regions.IsoWorldRegion;
import zombie.popman.ZombiePopulationManager;
import zombie.popman.ZombieStateFlags;

/** Test-only Lua hooks for Cleared Rooms (CRTest.place / CRTest.info / CRTest.call). Never ship. */
@Exposer.LuaClass
public final class CRTest {
    /** Ask the population manager to put a standing zombie on (x, y, z); returns how many zombies appeared. */
    public static double place(double x, double y, double z, double persistentId) {
        try {
            Method m = ZombiePopulationManager.class.getDeclaredMethod("addZombieStanding", float.class, float.class,
                float.class, IsoDirections.class, int.class, ZombieStateFlags.class, int.class);
            m.setAccessible(true);
            int before = IsoWorld.instance.currentCell.getZombieList().size();
            m.invoke(ZombiePopulationManager.instance, (float) x + 0.5f, (float) y + 0.5f, (float) z, IsoDirections.N,
                -1, new ZombieStateFlags(), (int) persistentId);
            int after = IsoWorld.instance.currentCell.getZombieList().size();
            // createRealZombieAlways adds to the add list; count those standing on the square as well
            int onSq = 0;
            IsoGridSquare sq = IsoWorld.instance.currentCell.getGridSquare((int) x, (int) y, (int) z);
            for (IsoZombie zed : IsoWorld.instance.currentCell.getZombieList())
                if (zed.persistentId == (int) persistentId) onSq++;
            return Math.max(after - before, onSq) + (sq == null ? 1000 : 0);
        } catch (Throwable t) {
            System.out.println("[CRTest] place failed: " + t + " / " + t.getCause());
            return -1;
        }
    }

    public static KahluaTable info(double x, double y, double z) {
        KahluaTable t = LuaManager.platform.newTable();
        IWorldRegion r = IsoRegions.getIsoWorldRegion((int) x, (int) y, (int) z);
        t.rawset("region", r != null);
        if (r instanceof IsoWorldRegion w) {
            t.rawset("id", (double) w.getID());
            t.rawset("enclosed", w.isEnclosed());
            t.rawset("size", (double) w.getSquareSize());
        }
        t.rawset("flags", (double) IsoRegions.getSquareFlags((int) x, (int) y, (int) z));
        try {
            Method p = Class.forName("clearedrooms.Enclosed").getMethod("protects", int.class, int.class, int.class);
            t.rawset("protects", p.invoke(null, (int) x, (int) y, (int) z));
        } catch (Throwable e) {
            t.rawset("protectsErr", e.toString());
        }
        return t;
    }

    /** Clear a private static collection in the mod, e.g. clearField("Enclosed", "claims"). */
    public static String clearField(String cls, String field) {
        try {
            java.lang.reflect.Field f = Class.forName("clearedrooms." + cls).getDeclaredField(field);
            f.setAccessible(true);
            java.util.Collection<?> c = (java.util.Collection<?>) f.get(null);
            int n = c.size();
            c.clear();
            return "cleared " + n;
        } catch (Throwable e) {
            return "error: " + e;
        }
    }

    /** Call a public static no-arg method in the mod, e.g. call("Enclosed", "saving"). */
    public static String call(String cls, String method) {
        try {
            Object o = Class.forName("clearedrooms." + cls).getMethod(method).invoke(null);
            return String.valueOf(o);
        } catch (Throwable e) {
            return "error: " + e + " / " + e.getCause();
        }
    }
}
