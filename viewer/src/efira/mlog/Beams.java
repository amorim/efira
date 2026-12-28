package efira.mlog;

import com.efira.app.modem.NrCsiReport;
import com.efira.app.modem.NrPanel;
import com.efira.app.modem.NrPrecoder;
import com.efira.app.modem.ResolvedSim;
import com.efira.app.modem.Sample;
import com.efira.app.modem.SimRadio;
import com.efira.app.ui.modem.CarrierBeams;
import com.efira.app.ui.modem.CarrierBeamsKt;
import com.efira.app.ui.modem.NrCarriersKt;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A SIM's 5G beams ({@code pages.beams}) as the app works them out ({@code CarrierBeams.beamsOf}), which looks back over 10 s
 * of readings: the viewers draw the result and count nothing themselves.
 */
final class Beams {
    private Beams() {
    }

    /**
     * A carrier each, PCell first, those something is known of; null when there is none. [sim] is {@link Export#framed}'s,
     * [samples] its readings up to the one shown.
     */
    static JSONArray of(SimRadio sim, List<Sample> samples) {
        ResolvedSim shown = Export.resolved(sim);
        JSONArray out = new JSONArray();
        for (CarrierBeams beams : CarrierBeamsKt.beamsOf(shown, samples, !NrCarriersKt.sa(shown))) out.put(carrier(beams));
        return out.isEmpty() ? null : out;
    }

    /**
     * {@code title}, {@code index} (its colour's place among the carriers); {@code ssb} — the SSB beams listed,
     * {@code [index, dBm or null]}, {@code used} the serving one; {@code cri} — the share of the reports that chose each
     * CSI-RS beam, whole %, null while none did, only where there is a choice, {@code chosen} the last one's; {@code ports},
     * {@code panel} of its CSI report; {@code trail} — {@code [column, row, share]} of the panel's grid, 1 at most;
     * {@code asked} — the precoder read against the panel; {@code srs}.
     */
    private static JSONObject carrier(CarrierBeams beams) {
        JSONObject out = new JSONObject().put("title", beams.getTitle()).put("index", beams.getIndex());
        JSONArray ssb = new JSONArray();
        for (int beam : beams.getBeams()) {
            Double rsrp = beams.getHeard().get(beam);
            // Not rounded: the page writes a tenth and takes the legend's colour from the same number as the app.
            ssb.put(new JSONArray().put(beam).put(rsrp == null || !Double.isFinite(rsrp) ? JSONObject.NULL : rsrp));
        }
        out.put("ssb", ssb).putOpt("used", beams.getCarrier().getSsb());
        NrCsiReport report = beams.getReport();
        if (report != null) {
            out.put("ports", report.getPorts());
            Integer count = report.getBeams();
            if (count != null && count > 1) {
                List<Double> shares = beams.getResources();
                JSONArray cri = new JSONArray();
                for (int beam = 0; beam < Math.min(count, CarrierBeamsKt.MOST_BEAMS); beam++) cri.put(shares == null ? JSONObject.NULL : Math.round(shares.get(beam)));
                out.put("cri", cri).putOpt("chosen", beams.getPmi() == null ? null : beams.getPmi().getCri());
            }
        }
        NrPanel panel = beams.getPanel();
        if (panel != null) {
            out.put("panel", new JSONObject().put("n1", panel.getN1()).put("n2", panel.getN2()).put("columns", panel.getColumns()).put("rows", panel.getRows()));
            JSONArray trail = new JSONArray();
            for (Map.Entry<Integer, Float> place : beams.getTrail().entrySet()) {
                trail.put(new JSONArray().put(place.getKey() % panel.getColumns()).put(place.getKey() / panel.getColumns()).put(Math.round(place.getValue() * 1000) / 1000.0));
            }
            out.put("trail", trail);
        }
        NrPrecoder asked = beams.getPrecoder();
        if (asked != null) {
            JSONObject told = new JSONObject().put("i1", new JSONArray().put(asked.getI11()).put(asked.getI12()).put(asked.getI13())).put("i2", asked.getI2())
                    .put("column", asked.getColumn()).put("row", asked.getRow()).put("width", asked.getWidth());
            if (asked.getSecond() != null) told.put("second", new JSONArray().put(asked.getSecond().getFirst()).put(asked.getSecond().getSecond()));
            out.put("asked", told);
        }
        if (beams.getCarrier().getBeamSetup() != null) out.putOpt("srs", beams.getCarrier().getBeamSetup().getSrs());
        return out;
    }
}
