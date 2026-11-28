package clearedrooms;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;

import zombie.ZomboidFileSystem;
import zombie.characters.IsoPlayer;
import zombie.iso.IsoCell;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoWorld;
import zombie.iso.SpriteDetails.IsoFlagType;
import zombie.iso.SpriteDetails.IsoObjectType;
import zombie.network.GameServer;

/**
 * Spaces a player walled in themselves. They have no RoomDef, so to the game (and to the room checks in
 * Indoor) they are outdoors, and the population manager may put zombies inside a sealed base on reload.
 *
 * An area counts as walled in when a flood fill from a square, stepping only across edges without a wall
 * (the cutN / cutW flags and door frames, the same test the game's IsoRegions uses; doors and windows
 * count as walls, open or not), stays within MAX_AREA squares and MAX_SPAN tiles across and never reaches
 * an unloaded square.
 * The fill runs on the live squares: the game's own IsoRegions data was tested and is not usable here,
 * because after a reload it is not ready when zombies are put back, and its saved copy of a freshly built
 * base can be stale (only the first wall of a burst of building was on disk).
 *
 * A walled-in area is protected like an explored room once a player has stood in it ("claimed" it), so
 * walled-in pockets nobody lives in behave as before. A claim is stored as one square inside the area,
 * in clearedrooms_claims.bin in the save. Main thread only.
 */
public final class Enclosed {
    private Enclosed() {}

    private static final String FILE = "clearedrooms_claims.bin";
    private static final int VERSION = 1;
    private static final int MAX_CLAIMS = 4096;
    /** Bigger areas, or areas wider or longer than MAX_SPAN, count as open ground. */
    private static final int MAX_AREA = 4096;
    private static final int MAX_SPAN = 128;
    private static final long SCAN_NANOS = 1_000_000_000L;
    private static final long CACHE_NANOS = 250_000_000L;

    /** Packed squares inside each claimed area, oldest first. */
    private static final LinkedHashSet<Long> claims = new LinkedHashSet<>();
    private static String loadedFor;
    private static long lastScan;
    private static final ArrayList<IsoPlayer> tmpPlayers = new ArrayList<>();

    /** Fill results for a short while: square -> its walled-in area, or OPEN. */
    private static final HashMap<Long, HashSet<Long>> cache = new HashMap<>();
    private static final HashSet<Long> OPEN = new HashSet<>();
    private static long cacheTime;

    static long pack(int x, int y, int z) {
        return ((long) x & 0xFFFFFL) << 28 | ((long) y & 0xFFFFFL) << 8 | ((long) z & 0xFFL);
    }

    private static int unpackX(long k) { return (int) (k >>> 28 & 0xFFFFFL); }
    private static int unpackY(long k) { return (int) (k >>> 8 & 0xFFFFFL); }
    private static int unpackZ(long k) { return (byte) (k & 0xFFL); }

    private static boolean wallN(IsoGridSquare sq) {
        return sq.has(IsoFlagType.cutN) || sq.has(IsoObjectType.doorFrN);
    }

    private static boolean wallW(IsoGridSquare sq) {
        return sq.has(IsoFlagType.cutW) || sq.has(IsoObjectType.doorFrW);
    }

    /** The walled-in area around (x, y, z), or OPEN. */
    private static HashSet<Long> area(int x, int y, int z) {
        long now = System.nanoTime();
        if (now - cacheTime > CACHE_NANOS) {
            cache.clear();
            cacheTime = now;
        }
        long start = pack(x, y, z);
        HashSet<Long> hit = cache.get(start);
        if (hit != null) return hit;

        IsoCell cell = IsoWorld.instance == null ? null : IsoWorld.instance.currentCell;
        HashSet<Long> seen = new HashSet<>();
        HashSet<Long> result = seen;
        ArrayDeque<IsoGridSquare> todo = new ArrayDeque<>();
        IsoGridSquare first = cell == null ? null : cell.getGridSquare(x, y, z);
        if (first == null) {
            result = OPEN;
        } else {
            seen.add(start);
            todo.add(first);
        }
        int minX = x, maxX = x, minY = y, maxY = y;
        while (!todo.isEmpty() && result != OPEN) {
            IsoGridSquare a = todo.poll();
            int ax = a.getX(), ay = a.getY();
            for (int dir = 0; dir < 4; dir++) {
                int bx = ax + (dir == 1 ? -1 : dir == 3 ? 1 : 0);
                int by = ay + (dir == 0 ? -1 : dir == 2 ? 1 : 0);
                long kb = pack(bx, by, z);
                if (seen.contains(kb)) continue;
                IsoGridSquare b = cell.getGridSquare(bx, by, z);
                if (b == null) { result = OPEN; break; } // unloaded: can't tell, so treat as open
                boolean blocked = switch (dir) {
                    case 0 -> wallN(a);   // north: a's north edge
                    case 1 -> wallW(a);   // west: a's west edge
                    case 2 -> wallN(b);   // south: b's north edge
                    default -> wallW(b);  // east: b's west edge
                };
                if (blocked) continue;
                seen.add(kb);
                minX = Math.min(minX, bx); maxX = Math.max(maxX, bx);
                minY = Math.min(minY, by); maxY = Math.max(maxY, by);
                if (seen.size() > MAX_AREA || maxX - minX >= MAX_SPAN || maxY - minY >= MAX_SPAN) {
                    result = OPEN;
                    break;
                }
                todo.add(b);
            }
        }
        // every square the fill reached is connected to the start, so it shares the answer
        for (long k : seen) cache.put(k, result);
        cache.put(start, result);
        return result;
    }

    private static synchronized void ensureLoaded() {
        String dir = ZomboidFileSystem.instance.getCurrentSaveDir();
        if (dir == null || dir.equals(loadedFor)) return;
        loadedFor = dir;
        claims.clear();
        cache.clear();
        File f = new File(ZomboidFileSystem.instance.getFileNameInCurrentSave(FILE));
        if (!f.isFile()) return;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(f)))) {
            int version = in.readInt();
            if (version != VERSION) throw new IllegalStateException("unknown version " + version);
            int n = in.readInt();
            for (int i = 0; i < n; i++) claims.add(in.readLong());
            System.out.println("[ClearedRooms] " + n + " walled-in player areas claimed in this save");
        } catch (Throwable t) {
            claims.clear();
            System.out.println("[ClearedRooms] could not read " + FILE + ": " + t);
        }
    }

    private static boolean nearClaim(int x, int y, int z) {
        for (long k : claims) {
            if (unpackZ(k) == z && Math.abs(unpackX(k) - x) < MAX_SPAN && Math.abs(unpackY(k) - y) < MAX_SPAN) return true;
        }
        return false;
    }

    private static boolean containsClaim(HashSet<Long> area) {
        if (area == OPEN) return false;
        for (long k : claims) if (area.contains(k)) return true;
        return false;
    }

    /**
     * Whether a square with no RoomDef is in a walled-in area a player has claimed, so zombies placed there
     * by the population manager should be checked against the list of zombies that were really inside.
     */
    public static synchronized boolean protects(int x, int y, int z) {
        ensureLoaded();
        if (claims.isEmpty() || !nearClaim(x, y, z)) return false;
        return containsClaim(area(x, y, z));
    }

    /** From the population manager's main-thread update: claim the walled-in areas players stand in. */
    public static void tick() {
        long now = System.nanoTime();
        if (now - lastScan < SCAN_NANOS) return;
        lastScan = now;
        try {
            synchronized (Enclosed.class) {
                ensureLoaded();
                tmpPlayers.clear();
                if (GameServer.server) {
                    tmpPlayers.addAll(GameServer.Players);
                } else {
                    for (IsoPlayer p : IsoPlayer.players) if (p != null) tmpPlayers.add(p);
                }
                for (int i = 0; i < tmpPlayers.size(); i++) {
                    IsoPlayer p = tmpPlayers.get(i);
                    if (p == null || p.isDead()) continue;
                    IsoGridSquare sq = p.getCurrentSquare();
                    if (sq == null || sq.getRoom() != null) continue;
                    HashSet<Long> a = area(sq.getX(), sq.getY(), sq.getZ());
                    if (a == OPEN || containsClaim(a)) continue;
                    if (claims.size() >= MAX_CLAIMS) claims.remove(claims.iterator().next());
                    claims.add(pack(sq.getX(), sq.getY(), sq.getZ()));
                    System.out.println("[ClearedRooms] claimed walled-in area at " + sq.getX() + "," + sq.getY()
                        + "," + sq.getZ() + " (" + a.size() + " squares)");
                }
                tmpPlayers.clear();
            }
        } catch (Throwable t) {
            System.out.println("[ClearedRooms] claim scan failed: " + t);
        }
    }

    /** On world save. */
    public static synchronized void saving() {
        try {
            ensureLoaded();
            File f = new File(ZomboidFileSystem.instance.getFileNameInCurrentSave(FILE));
            File tmp = new File(f.getPath() + ".tmp");
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(tmp)))) {
                out.writeInt(VERSION);
                out.writeInt(claims.size());
                for (long k : claims) out.writeLong(k);
            }
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Throwable t) {
            System.out.println("[ClearedRooms] saving the claims failed: " + t);
        }
    }

    public static synchronized void worldStopped() {
        loadedFor = null;
        claims.clear();
        cache.clear();
    }
}
