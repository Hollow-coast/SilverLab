import com.silverlab.film.engine.*;
import java.nio.file.*;
import java.io.*;
import java.util.*;

// Run from the project root using the compiled Android Kotlin classes.
public class DensityReference {
    public static void main(String[] args) throws Exception {
        Map<String, FilmProfileData> profiles = new HashMap<>();
        Map<String, FilmStock> stocks = new HashMap<>();
        for (var stock : FilmStocks.INSTANCE.getALL()) {
            stocks.put(stock.getId(), stock);
            String key = stock.getProfileId();
            if (key == null) continue;
            Path base = Path.of("app/src/main/assets/filmprofiles");
            Path v2 = base.resolve("v2/"+key+".slfp2");
            var bytes = Files.readAllBytes(Files.exists(v2) ? v2 : base.resolve(key+".slfp"));
            profiles.put(stock.getId(), FilmProfileCodec.INSTANCE.decode(key, bytes));
        }
        if (args.length == 1 && args[0].equals("--grain")) {
            for (var stock : FilmStocks.INSTANCE.getALL()) {
                var profile = profiles.get(stock.getId());
                int c = stock.isMonochrome() ? 0 : 1;
                float min = stock.getDMinG(), max = stock.getDMaxG();
                if (profile != null) {
                    var curve = profile.curveForChannel(c);
                    min = curve.getDensityMin();
                    max = curve.getDensityMax();
                }
                System.out.printf(Locale.ROOT, "%s %f %f %f %f %f %d %d %d%n",
                    stock.getId(),stock.getCrystalRadius(),stock.getCrystalClumping(),
                    Sensitometry.INSTANCE.grainAmplitude(stock,1f),min,max,
                    stock.isMonochrome()?1:0,stock.isReversal()?1:0,stock.getRmsGranularity());
            }
            return;
        }
        // Calibration runner only. Process-local override for a candidate or the original projection.
        String trial = System.getenv("SLFP_PORTRA_TRIAL");
        if (trial != null) {
            var m = profiles.get("kodak_portra_400").getPhysical().getSpectrum().getExposure();
            String[] fields = trial.split(",");
            if (fields.length!=9) throw new IllegalArgumentException();
            for (int i=0;i<9;i++) m[i]=Float.parseFloat(fields[i]);
        }
        var input = new BufferedReader(new InputStreamReader(System.in));
        String line;
        while ((line = input.readLine()) != null) {
            var fields = line.split(" ");
            var stock = stocks.get(fields[0]);
            var profile = profiles.get(fields[0]);
            float[] rgb = new float[3];
            for (int c=0;c<3;c++) rgb[c] = Float.parseFloat(fields[c+1]);
            var d = Sensitometry.INSTANCE.developedDensity(rgb, stock, stock.getBalanceCct(), 1, 0, 0, 0, null, profile,
                "1".equals(System.getenv("SLFP_SPECTRAL81")));
            float[] span = {stock.getDMaxR()-stock.getDMinR(),stock.getDMaxG()-stock.getDMinG(),stock.getDMaxB()-stock.getDMinB()};
            for (int c=0;c<3;c++) {
                if (profile != null) {
                    var curve = profile.curveForChannel(c);
                    span[c] = curve.getDensityMax()-curve.getDensityMin();
                }
                System.out.print(d[c]*span[c]+(c==2?"\n":" "));
            }
        }
    }
}
