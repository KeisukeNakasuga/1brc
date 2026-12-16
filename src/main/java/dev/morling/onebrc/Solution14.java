package dev.morling.onebrc;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.TreeMap;
import java.util.Arrays;
import java.nio.charset.StandardCharsets;

public class Solution14 {

    private static final String FILE = "./measurements.txt";

    // byte[]の任意の位置から8バイトをlongとして読む(リトルエンディアン: buf[i]が最下位バイトになる)
    private static final VarHandle LONG_VIEW = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    // 読み込みバッファの大きさ。行頭から16バイト読んでもはみ出さないように、配列はこれより16バイト大きく取る
    private static final int BUF_SIZE = 1 << 20; // 1MB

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
        MeasurementAggregator getShort(long name1, long name2, byte[] buf, int start, int len, int hash) {
            int idx = hash & (SIZE - 1);
            while (true) {
                MeasurementAggregator val = vals[idx];
                if (val == null) {
                    names1[idx] = name1;
                    names2[idx] = name2;
                    return insert(idx, buf, start, len);
                }
                if (names1[idx] == name1 && names2[idx] == name2) {
                    return val;
                }
                idx = (idx + 1) & (SIZE - 1); // アクセスしたインデックスが埋まっていたら隣を使う
            }
        }

        // 新しい地点を登録する。出力用に地点名のbyte[]も持っておく
        private MeasurementAggregator insert(int idx, byte[] buf, int start, int len) {
            keys[idx] = Arrays.copyOfRange(buf, start, start + len);
            vals[idx] = new MeasurementAggregator();
            return vals[idx];
        }

        // 16バイト以上の地点名(約2%)は、これまでどおりArrays.equalsで比べる
        MeasurementAggregator get(byte[] buf, int start, int len, int hash) {
            int idx = hash & (SIZE - 1);
            while (true) {
                byte[] key = keys[idx];
                if (key == null) {
                    return insert(idx, buf, start, len);
                }
                if (Arrays.equals(key, 0, key.length, buf, start, start + len)) {
                    return vals[idx];
                }
                idx = (idx + 1) & (SIZE - 1); // アクセスしたインデックスが埋まっていたら隣を使う
            }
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

    // start ～ endの範囲を集計する(地点名と気温のパース以外はSolution6と同じ)
    private static StationTable process(FileChannel ch, long start, long end) throws IOException {
        StationTable table = new StationTable();
        byte[] buf = new byte[BUF_SIZE + 16]; // 末尾の行でも16バイト読めるように16バイト余分に取る
        int len = 0;
        long filePos = start;

        while (filePos < end) {
            // 担当範囲の終わりを越えて読まないように、読む量を制限する
            int want = (int) Math.min(BUF_SIZE - len, end - filePos);
            int n = ch.read(ByteBuffer.wrap(buf, len, want), filePos);
            if (n <= 0)
                break;
            filePos += n;
            len += n;

            // 改行の位置(= 改行以降を次回のループで使う)をメモする
            // lastには改行を手がかりに「途中で切れたバイト」分読み戻しておく
            int last = len - 1;
            while (buf[last] != '\n')
                last--;

            int pos = 0;
            while (pos <= last) {
                int lineStart = pos;
                // 地点名の先頭16バイトを、ループせずに必ず読む(SWAR)
                // 地点名の約98%は16バイト未満なので、ほとんどの行は分岐なしで処理できる
                // (Solution12は「1回で抜けるか2回で抜けるか」がほぼ半々で、ループの分岐が外れやすかった)
                long word1 = (long) LONG_VIEW.get(buf, pos);
                long word2 = (long) LONG_VIEW.get(buf, pos + 8);
                long mask1 = findSemicolon(word1);
                long mask2 = findSemicolon(word2);
                long h;
                MeasurementAggregator agg;
                if ((mask1 | mask2) != 0) {
                    // ';'がwordの何バイト目か(0～7)。wordに';'がなければ8になる
                    int semi1 = Long.numberOfTrailingZeros(mask1) >>> 3;
                    int semi2 = Long.numberOfTrailingZeros(mask2) >>> 3;
                    // word1に';'がないとき(semi1 == 8)だけ全ビット1、それ以外は0
                    long use2 = -(long) (semi1 >>> 3);
                    // ';'より前のバイトだけを残す。word1に';'があればword2は丸ごと0にする
                    long name1 = word1 & KEEP[semi1];
                    long name2 = word2 & KEEP[semi2] & use2;
                    h = ((name1 * HASH_PRIME) ^ name2) * HASH_PRIME;
                    pos += semi1 + (semi2 & (int) use2);
                    // 地点名の比較も、読んだlong 2つをそのまま使う
                    agg = table.getShort(name1, name2, buf, lineStart, pos - lineStart, foldHash(h));
                }
                else {
                    // 16バイト以上の長い地点名(約2%)だけ、残りを8バイトずつ探す(Solution12と同じ)
                    h = ((word1 * HASH_PRIME) ^ word2) * HASH_PRIME;
                    pos += 16;
                    long nameWord;
                    long mask;
                    while ((mask = findSemicolon(nameWord = (long) LONG_VIEW.get(buf, pos))) == 0) {
                        h = (h ^ nameWord) * HASH_PRIME;
                        pos += 8;
                    }
                    int semi = Long.numberOfTrailingZeros(mask) >>> 3;
                    h = (h ^ (nameWord & KEEP[semi])) * HASH_PRIME;
                    pos += semi;
                    agg = table.get(buf, lineStart, pos - lineStart, foldHash(h));
                }
                pos++;

                // 気温の先頭から8バイトをまとめて読み、分岐なしでパースする(SWAR)
                long word = (long) LONG_VIEW.get(buf, pos);
                // '.'(0x2E)はbit4が0、数字(0x30～0x39)はbit4が1。'.'が来うる1～3バイト目のbit4を調べる
                // dotPosは'.'のバイトのbit4の位置(1バイト目なら12、2バイト目なら20、3バイト目なら28)
                int dotPos = Long.numberOfTrailingZeros(~word & 0x10101000L);
                int val = parseTemperature(word, dotPos);
                // '.'の後ろは「小数第1位 + 改行」の2バイトなので、次の行の先頭は'.'の位置 + 3バイト目
                pos += (dotPos >>> 3) + 3;

                agg.min = Math.min(agg.min, val);
                agg.max = Math.max(agg.max, val);
                agg.sum += val;
                agg.count++;
            }

            int rest = len - (last + 1);
            System.arraycopy(buf, last + 1, buf, 0, rest);
            len = rest;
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
