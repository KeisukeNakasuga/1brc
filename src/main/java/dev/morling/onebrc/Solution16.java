package dev.morling.onebrc;

import java.io.IOException;
import java.lang.ref.Reference;
import java.lang.reflect.Field;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.TreeMap;
import java.nio.charset.StandardCharsets;

import sun.misc.Unsafe;

public class Solution16 {

    private static final String FILE = "./measurements.txt";

    // Unsafeを使うと、アドレスを指定してメモリを直接読める(範囲チェックなし。Solution8と同じ)
    private static final Unsafe UNSAFE;
    // MappedByteBufferが内部で持っている「マップ領域の先頭アドレス」(Buffer.address)の位置
    private static final long ADDRESS_OFFSET;

    static {
        try {
            Field f = Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            UNSAFE = (Unsafe) f.get(null);
            ADDRESS_OFFSET = UNSAFE.objectFieldOffset(Buffer.class.getDeclaredField("address"));
        }
        catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    // MappedByteBufferはint添字なので1回にマップできるのは2GB未満。余裕をもって1GBずつマップする
    private static final long MAP_WINDOW = 1L << 30;

    // 行頭から読みうる最大のバイト数より大きい余白(1行は最大でも 100+1+5+1 バイト程度)
    // 行頭がこの余白より手前にあれば、地点名と気温を8バイト単位で読んでもマップの外に出ない
    private static final long READ_AHEAD = 128;

    // 8バイト単位のハッシュで使う掛け算の定数(黄金比由来の奇数。掛けるとビットがよく混ざる)
    private static final long HASH_PRIME = 0x9E3779B97F4A7C15L;

    // KEEP[k]は下位kバイトだけを残すマスク(k = 0～8)。';'より前のバイトだけを残すのに使う
    // 1L << 64 は 1L << 0 と同じになってしまうので、計算せずに表にしておく
    private static final long[] KEEP = {
            0x0L, 0xFFL, 0xFFFFL, 0xFFFFFFL, 0xFFFFFFFFL,
            0xFFFFFFFFFFL, 0xFFFFFFFFFFFFL, 0xFFFFFFFFFFFFFFL, 0xFFFFFFFFFFFFFFFFL
    };

    private static record ResultRow(double min, double mean, double max) {
        public String toString() {
            return round(min) + "/" + round(mean) + "/" + round(max);
        }

        private double round(double value) {
            return Math.round(value * 10.0) / 10.0;
        }
    };

    private static class MeasurementAggregator {
        private int min = Integer.MAX_VALUE;
        private int max = Integer.MIN_VALUE;
        private long sum;
        private long count;
    }

    private static class StationTable {
        private static final int SIZE = 1 << 16; // 65536 stationは最大10000なので大きさは十分
        private final byte[][] keys = new byte[SIZE][];
        private final MeasurementAggregator[] vals = new MeasurementAggregator[SIZE];
        // 16バイト未満の地点名を2つのlongとして持つ(';'以降のバイトは0)。16バイト以上の地点名は0のまま
        // 地点名に0のバイトは含まれないので、短い地点名のname1が0になることはなく、長い地点名と取り違えない
        private final long[] names1 = new long[SIZE];
        private final long[] names2 = new long[SIZE];

        // 16バイト未満の地点名を、longの比較2回で探す(Arrays.equalsのような長さによる分岐がない)
        MeasurementAggregator getShort(long name1, long name2, long start, int len, int hash) {
            int idx = hash & (SIZE - 1);
            while (true) {
                MeasurementAggregator val = vals[idx];
                if (val == null) {
                    names1[idx] = name1;
                    names2[idx] = name2;
                    return insert(idx, start, len);
                }
                if (names1[idx] == name1 && names2[idx] == name2) {
                    return val;
                }
                idx = (idx + 1) & (SIZE - 1); // アクセスしたインデックスが埋まっていたら隣を使う
            }
        }

        // 新しい地点を登録する。出力用に、アドレスstartから地点名をbyte[]にコピーしておく
        private MeasurementAggregator insert(int idx, long start, int len) {
            byte[] key = new byte[len];
            UNSAFE.copyMemory(null, start, key, Unsafe.ARRAY_BYTE_BASE_OFFSET, len);
            keys[idx] = key;
            vals[idx] = new MeasurementAggregator();
            return vals[idx];
        }

        // 16バイト以上の地点名(約2%)は、1バイトずつ比べる(Solution8と同じ)
        MeasurementAggregator get(long start, int len, int hash) {
            int idx = hash & (SIZE - 1);
            while (true) {
                byte[] key = keys[idx];
                if (key == null) {
                    return insert(idx, start, len);
                }
                if (equalsKey(key, start, len)) {
                    return vals[idx];
                }
                idx = (idx + 1) & (SIZE - 1); // アクセスしたインデックスが埋まっていたら隣を使う
            }
        }

        // アドレスstartからlenバイトとkeyを1バイトずつ比較する
        private static boolean equalsKey(byte[] key, long start, int len) {
            if (key.length != len)
                return false;
            for (int i = 0; i < len; i++) {
                if (key[i] != UNSAFE.getByte(start + i))
                    return false;
            }
            return true;
        }
    }

    // ファイルをスレッドの個数(nThreads)分に分割し、各区切りを「次の改行の直後」までずらす(綺麗に分割する)
    // bounds[i] ～ bounds[i+1] がi番目のスレッドの担当範囲
    private static long[] splitFile(FileChannel ch, int nThreads) throws IOException {
        long size = ch.size();
        long[] bounds = new long[nThreads + 1];
        bounds[nThreads] = size;
        ByteBuffer bb = ByteBuffer.allocate(256); // 1行は最大でも 100+1+5+1 バイト程度
        for (int i = 1; i < nThreads; i++) {
            long pos = Math.max(size * i / nThreads, bounds[i - 1]);
            bb.clear();
            ch.read(bb, pos);
            int j = 0;
            while (j < bb.position() && bb.get(j) != '\n')
                j++;
            bounds[i] = Math.min(pos + j + 1, size);
        }
        return bounds;
    }

    // 掛け算で上位ビットに集まった情報を下位に折りたたむ(StationTableは下位16ビットを使う)
    private static int foldHash(long h) {
        return (int) (h ^ (h >>> 32));
    }

    // 8バイトのwordの中で';'(0x3B)のバイトだけ最上位ビット(0x80)が立ったマスクを返す。';'がなければ0
    // ';'とXORすると';'のバイトだけ0になり、「0のバイトを探す」定番のビット演算で見つけられる
    // 最初の';'より上のバイトに誤検出が出ることがあるが、使うのは一番下の';'だけなので問題ない
    private static long findSemicolon(long word) {
        long input = word ^ 0x3B3B3B3B3B3B3B3BL;
        return (input - 0x0101010101010101L) & ~input & 0x8080808080808080L;
    }

    // 気温を分岐なしでパースする(Quan Anh Mai氏の方法。CalculateAverage_thomaswueなどの上位解で使われている)
    // wordは気温の先頭から読んだ8バイト。改行より後ろのバイトはごみでも結果に影響しない
    // 返り値は10倍した気温(例: "-12.3" → -123)
    private static int parseTemperature(long word, int dotPos) {
        int shift = 28 - dotPos;
        // 先頭が'-'(0x2D)ならbit4が0なので、~wordのbit4を最上位に送って算術シフトすると-1、それ以外は0になる
        long signed = (~word << 59) >> 63;
        // 負の数なら先頭バイト('-')を0にして消す
        long designMask = ~(signed & 0xFF);
        // '.'の位置をそろえて、各桁のASCIIコードの下位4ビット(= 数字の値)だけを残す
        // 結果は 0xUU00TTHH00 の形になる(UU: 小数第1位, TT: 1の位, HH: 10の位)
        long digits = ((word & designMask) << shift) & 0x0F000F0F00L;
        // 1回の掛け算で HH * 100 + TT * 10 + UU を bit32 からの位置に集める
        long absValue = ((digits * 0x640a0001) >>> 32) & 0x3FF;
        // signedが-1なら符号を反転する(x ^ -1 - (-1) = -x)
        return (int) ((absValue ^ signed) - signed);
    }

    // アドレスposから始まる1行を集計し、次の行頭のアドレスを返す(中身はSolution15のループ1回分と同じ)
    // UNSAFE.getLongはCPUのバイト順で読む。x86はリトルエンディアンなので、LONG_VIEWと同じ並びになる
    // JITは大きすぎるメソッドを呼び出し元に展開(インライン化)しないので、めったに通らない
    // 長い地点名の処理はprocessLongLineに分けて、このメソッドを小さく保つ
    private static long processLine(StationTable table, long pos) {
        // 地点名の先頭16バイトを、ループせずに必ず読む(SWAR)
        long word1 = UNSAFE.getLong(pos);
        long word2 = UNSAFE.getLong(pos + 8);
        long mask1 = findSemicolon(word1);
        long mask2 = findSemicolon(word2);
        if ((mask1 | mask2) == 0) {
            return processLongLine(table, pos, word1, word2);
        }
        // ';'がwordの何バイト目か(0～7)。wordに';'がなければ8になる
        int semi1 = Long.numberOfTrailingZeros(mask1) >>> 3;
        int semi2 = Long.numberOfTrailingZeros(mask2) >>> 3;
        // word1に';'がないとき(semi1 == 8)だけ全ビット1、それ以外は0
        long use2 = -(long) (semi1 >>> 3);
        // ';'より前のバイトだけを残す。word1に';'があればword2は丸ごと0にする
        long name1 = word1 & KEEP[semi1];
        long name2 = word2 & KEEP[semi2] & use2;
        long h = ((name1 * HASH_PRIME) ^ name2) * HASH_PRIME;
        int nameLen = semi1 + (semi2 & (int) use2);
        // 地点名の比較も、読んだlong 2つをそのまま使う
        MeasurementAggregator agg = table.getShort(name1, name2, pos, nameLen, foldHash(h));
        return recordTemperature(agg, pos + nameLen + 1);
    }

    // 16バイト以上の長い地点名(約2%)の行を集計する。残りを8バイトずつ探す
    private static long processLongLine(StationTable table, long lineStart, long word1, long word2) {
        long h = ((word1 * HASH_PRIME) ^ word2) * HASH_PRIME;
        long pos = lineStart + 16;
        long nameWord;
        long mask;
        while ((mask = findSemicolon(nameWord = UNSAFE.getLong(pos))) == 0) {
            h = (h ^ nameWord) * HASH_PRIME;
            pos += 8;
        }
        int semi = Long.numberOfTrailingZeros(mask) >>> 3;
        h = (h ^ (nameWord & KEEP[semi])) * HASH_PRIME;
        pos += semi;
        MeasurementAggregator agg = table.get(lineStart, (int) (pos - lineStart), foldHash(h));
        return recordTemperature(agg, pos + 1);
    }

    // アドレスposから始まる気温を読んでaggに足し、次の行頭のアドレスを返す
    private static long recordTemperature(MeasurementAggregator agg, long pos) {
        // 気温の先頭から8バイトをまとめて読み、分岐なしでパースする(SWAR)
        long word = UNSAFE.getLong(pos);
        // '.'(0x2E)はbit4が0、数字(0x30～0x39)はbit4が1。'.'が来うる1～3バイト目のbit4を調べる
        int dotPos = Long.numberOfTrailingZeros(~word & 0x10101000L);
        int val = parseTemperature(word, dotPos);

        agg.min = Math.min(agg.min, val);
        agg.max = Math.max(agg.max, val);
        agg.sum += val;
        agg.count++;
        // '.'の後ろは「小数第1位 + 改行」の2バイトなので、次の行の先頭は'.'の位置 + 3バイト目
        return pos + (dotPos >>> 3) + 3;
    }

    // アドレスposから始まる行を、行頭がlimitに達するまで1行ずつ集計し、次に処理する行頭のアドレスを返す
    private static long processLines(StationTable table, long pos, long limit) {
        while (pos < limit) {
            pos = processLine(table, pos);
        }
        return pos;
    }

    // pより後ろで最初の行頭(直前のバイトが改行になる位置)を返す
    private static long nextLineStart(long p) {
        while (UNSAFE.getByte(p - 1) != '\n') {
            p++;
        }
        return p;
    }

    // これより小さい範囲は3つに分けずに1行ずつ処理する(分け目が範囲の外に出ないように)
    private static final long MIN_INTERLEAVE = 1L << 20; // 1MB

    // start ～ limitの範囲を行の区切りで3つに分け、1回のループで3つの範囲から1行ずつ処理する
    // 1行の処理は「行頭を読む → ';'を探す → 気温を読む → 次の行頭が決まる」と一直線につながっていて、
    // 前の結果を待つ間CPUの計算器が空く(依存の鎖)。互いに関係のない3行を並べると、
    // 1つの行が待っている間に、CPUは別の行の命令を進められる
    // 返り値はprocessLinesと同じく、limit以降で最初の行頭のアドレス
    private static long processInterleaved(StationTable table, long start, long limit) {
        long len = limit - start;
        if (len < MIN_INTERLEAVE) {
            return processLines(table, start, limit);
        }
        long split1 = nextLineStart(start + len / 3);
        long split2 = nextLineStart(start + len / 3 * 2);
        long a = start;
        long b = split1;
        long c = split2;
        // 3つとも行が残っている間は、3行ずつまとめて処理する
        while (a < split1 && b < split2 && c < limit) {
            a = processLine(table, a);
            b = processLine(table, b);
            c = processLine(table, c);
        }
        // 先に終わらなかった範囲の残りを1行ずつ処理する
        processLines(table, a, split1);
        processLines(table, b, split2);
        return processLines(table, c, limit);
    }

    // start ～ endの範囲をmmapして集計する
    // 1回のマップは最大1GB。マップの終わりより先にREAD_AHEADバイト余分にマップしておき、
    // マップの終わりをまたぐ行も、そのままアドレスで読めるようにする
    private static StationTable process(FileChannel ch, long start, long end) throws IOException {
        StationTable table = new StationTable();
        long fileSize = ch.size();
        long filePos = start;

        while (filePos < end) {
            long windowEnd = Math.min(filePos + MAP_WINDOW, end);
            // ファイルが続いていれば、windowEndの先READ_AHEADバイトまでマップする
            long mapEnd = Math.min(windowEnd + READ_AHEAD, fileSize);
            MappedByteBuffer buf = ch.map(FileChannel.MapMode.READ_ONLY, filePos, mapEnd - filePos);
            long base = UNSAFE.getLong(buf, ADDRESS_OFFSET); // マップ領域の先頭アドレス

            if (mapEnd - windowEnd >= READ_AHEAD) {
                // windowEndより手前で始まる行は、すべてマップの中で読める
                long next = processInterleaved(table, base, base + (windowEnd - filePos));
                filePos += next - base;
            }
            else {
                // ファイルの末尾: 最後の数行は8バイト単位で読むとファイルの外に出てしまう
                // 行頭が「マップの終わり - READ_AHEAD」より手前の行だけをマップから読む
                long safeLimit = Math.max(mapEnd - READ_AHEAD, filePos);
                long next = processInterleaved(table, base, base + (safeLimit - filePos));
                long done = filePos + (next - base);
                // 残り(READ_AHEAD + 1行程度)は、余白付きのメモリにコピーしてから同じループで読む
                long rest = end - done;
                long tmp = UNSAFE.allocateMemory(rest + READ_AHEAD);
                UNSAFE.setMemory(tmp + rest, READ_AHEAD, (byte) 0);
                UNSAFE.copyMemory(next, tmp, rest);
                processLines(table, tmp, tmp + rest);
                UNSAFE.freeMemory(tmp);
                filePos = end;
            }
            // bufがGCで回収されるとマップが解除され、アドレスを読むとJVMごと落ちる
            // 読み終わるまでbufを生かしておく
            Reference.reachabilityFence(buf);
        }
        return table;
    }

    /**
     * 使用するスレッド数を返却する
     * 指定がなければ論理コア数を取得して返却する
     */
    private static int getNThreads(String[] args) {
        return args.length > 0 ? Integer.parseInt(args[0]) : Runtime.getRuntime().availableProcessors();
    }

    public static void main(String[] args) throws Exception {
        int nThreads = getNThreads(args);

        try (var ch = FileChannel.open(Paths.get(FILE), StandardOpenOption.READ)) {
            long[] bounds = splitFile(ch, nThreads);

            // 各スレッドが自分専用のStationTableに集計する(共有しないのでロック不要)
            StationTable[] tables = new StationTable[nThreads];
            Thread[] threads = new Thread[nThreads];
            for (int i = 0; i < nThreads; i++) {
                final int t = i;
                threads[i] = new Thread(() -> {
                    try {
                        tables[t] = process(ch, bounds[t], bounds[t + 1]);
                    }
                    catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                });
                threads[i].start();
            }
            for (Thread th : threads)
                th.join();

            // スレッドごとの結果を地点名ごとにまとめる
            Map<String, MeasurementAggregator> merged = new TreeMap<>();
            for (StationTable table : tables) {
                for (int idx = 0; idx < StationTable.SIZE; idx++) {
                    if (table.keys[idx] == null)
                        continue;
                    var a = table.vals[idx];
                    var m = merged.computeIfAbsent(
                            new String(table.keys[idx], StandardCharsets.UTF_8), k -> new MeasurementAggregator());
                    m.min = Math.min(m.min, a.min);
                    m.max = Math.max(m.max, a.max);
                    m.sum += a.sum;
                    m.count += a.count;
                }
            }

            Map<String, ResultRow> res = new TreeMap<>();
            for (var e : merged.entrySet()) {
                var a = e.getValue();
                res.put(e.getKey(), new ResultRow(a.min / 10.0, (a.sum / 10.0) / a.count, a.max / 10.0));
            }

            System.out.println(res);
        }
    }
}
