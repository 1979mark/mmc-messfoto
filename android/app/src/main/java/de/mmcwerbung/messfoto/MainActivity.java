package de.mmcwerbung.messfoto;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.pm.PackageInstaller;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ArrayAdapter;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.core.content.FileProvider;
import androidx.webkit.WebViewAssetLoader;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * MMC Messfoto als Android-App. MMC-Werbung, Mark Müller-Chytry.
 * Zeigt die Web-App aus dem Ordner "web" und verbindet sich selbst per Bluetooth mit dem Bosch GLM 50 C.
 * Messwerte gehen an die Seite über window.glmDaten(hex), der Zustand über window.glmStatus(zustand, text).
 */
public class MainActivity extends Activity {
    static final String START = "https://appassets.androidplatform.net/assets/index.html";
    static final UUID DIENST = UUID.fromString("02a6c0d0-0451-4000-b000-fb3210111989");
    static final UUID MERKMAL = UUID.fromString("02a6c0d1-0451-4000-b000-fb3210111989");
    static final UUID MELDUNG = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    static final byte[] START_BEFEHL = {(byte) 0xC0, 0x55, 0x02, 0x01, 0x00, 0x1A};
    static final int DATEI = 1, BT_AN = 2, RECHTE = 3;
    // Updates kommen aus dem GitHub-Projekt 1979mark/mmc-messfoto, Zweig android-app
    static final String UPDATE_INFO = "https://raw.githubusercontent.com/1979mark/mmc-messfoto/android-app/VERSION.txt";
    static final String UPDATE_APK = "https://raw.githubusercontent.com/1979mark/mmc-messfoto/android-app/MMC_Messfoto.apk";
    static final String INSTALL_AKTION = "de.mmcwerbung.messfoto.UPDATE_STATUS";
    boolean updateLaeuft = false;

    WebView web;
    WebViewAssetLoader lader;
    SharedPreferences einst;
    ValueCallback<Uri[]> dateiRueckruf;
    Uri kameraBild;
    final Handler haupt = new Handler(Looper.getMainLooper());

    // Bluetooth
    BluetoothAdapter adapter;
    BluetoothGatt gatt;
    BluetoothDevice geraet;
    BluetoothGattCharacteristic merkmal;
    boolean gewolltGetrennt = false, verbunden = false, sucht = false;
    int versuche = 0, suchRunden = 0;
    ScanCallback suche;
    AlertDialog auswahl;
    final List<BluetoothDevice> gefunden = new ArrayList<>();
    ArrayAdapter<String> liste;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle s) {
        super.onCreate(s);
        einst = getSharedPreferences("messfoto", MODE_PRIVATE);
        BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        adapter = bm == null ? null : bm.getAdapter();

        FrameLayout rahmen = new FrameLayout(this);
        web = new WebView(this);
        rahmen.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(rahmen);

        lader = new WebViewAssetLoader.Builder().addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this)).build();
        WebSettings w = web.getSettings();
        w.setJavaScriptEnabled(true);
        w.setDomStorageEnabled(true);
        w.setDatabaseEnabled(true);
        w.setMediaPlaybackRequiresUserGesture(false);
        w.setUserAgentString(w.getUserAgentString() + " MessfotoApp/" + version());
        web.addJavascriptInterface(new Bruecke(), "MessfotoApp");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return lader.shouldInterceptRequest(r.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if ("appassets.androidplatform.net".equals(u.getHost())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> rueckruf, FileChooserParams p) {
                if (dateiRueckruf != null) dateiRueckruf.onReceiveValue(null);
                dateiRueckruf = rueckruf;
                dateiWaehlen(p);
                return true;
            }
        });

        if (s != null) web.restoreState(s); else web.loadUrl(START);
        // Beim Start einmal still nach einem Update sehen
        haupt.postDelayed(() -> updatePruefen(false), 3000);
    }

    String version() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception e) { return "?"; }
    }

    void meldung(String t) { haupt.post(() -> Toast.makeText(this, t, Toast.LENGTH_LONG).show()); }

    /** Ruft eine Funktion der Seite auf, z. B. js("glmStatus", "ok", "GLM verbunden"). */
    void js(String funktion, String... werte) {
        StringBuilder b = new StringBuilder("window.").append(funktion).append("&&window.").append(funktion).append("(");
        for (int i = 0; i < werte.length; i++) { if (i > 0) b.append(','); b.append(JSONObject.quote(werte[i])); }
        b.append(")");
        haupt.post(() -> web.evaluateJavascript(b.toString(), null));
    }

    void status(String zustand, String text) { js("glmStatus", zustand, text); }

    // ------------------------------------------------------------ Brücke für die Seite

    class Bruecke {
        @JavascriptInterface
        public String version() { return MainActivity.this.version(); }

        @JavascriptInterface
        public void verbinden() { haupt.post(MainActivity.this::verbindenStarten); }

        @JavascriptInterface
        public void neuesGeraet() { haupt.post(() -> { einst.edit().remove("glm").apply(); trennenIntern(); verbindenStarten(); }); }

        @JavascriptInterface
        public void trennen() { haupt.post(() -> { gewolltGetrennt = true; trennenIntern(); status("aus", "GLM verbinden"); }); }

        @JavascriptInterface
        public boolean istVerbunden() { return verbunden; }

        @JavascriptInterface
        public void updatePruefen() { MainActivity.this.updatePruefen(true); }

        /** Bild, PDF oder Tabelle speichern (Bilder in die Galerie, Rest in Downloads) und danach teilen. */
        @JavascriptInterface
        public void teilen(String base64, String name, String mime) { new Thread(() -> speichernUndTeilen(base64, name, mime)).start(); }
    }

    // ------------------------------------------------------------ Bluetooth: Rechte und Einschalten

    String[] noetigeRechte() {
        if (Build.VERSION.SDK_INT >= 31) return new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT};
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    boolean hatRechte() {
        for (String r : noetigeRechte()) if (checkSelfPermission(r) != PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    @SuppressLint("MissingPermission")
    void verbindenStarten() {
        if (adapter == null) { status("fehler", "GLM verbinden"); meldung("Dieses Handy hat kein Bluetooth."); return; }
        if (!hatRechte()) { requestPermissions(noetigeRechte(), RECHTE); return; }
        if (!adapter.isEnabled()) {
            try { startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), BT_AN); }
            catch (Exception e) { meldung("Bitte Bluetooth am Handy einschalten."); status("aus", "GLM verbinden"); }
            return;
        }
        gewolltGetrennt = false;
        versuche = 0;
        String gemerkt = einst.getString("glm", null);
        if (gemerkt != null && BluetoothAdapter.checkBluetoothAddress(gemerkt)) {
            status("wait", "Verbinde ...");
            verbindeMit(adapter.getRemoteDevice(gemerkt));
            // Kommt der gemerkte GLM nicht in 8 Sekunden, wird neu gesucht
            haupt.postDelayed(() -> { if (!verbunden && !gewolltGetrennt && !sucht) { trennenIntern(); suchen(); } }, 8000);
        } else {
            suchen();
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] rechte, int[] ergebnis) {
        if (code != RECHTE) return;
        if (hatRechte()) verbindenStarten();
        else {
            status("aus", "GLM verbinden");
            new AlertDialog.Builder(this).setTitle("Bluetooth-Recht fehlt")
                    .setMessage("Ohne die Berechtigung \"Geräte in der Nähe\" kann Messfoto den GLM nicht finden. Du kannst sie in den App-Einstellungen erlauben.")
                    .setPositiveButton("Einstellungen öffnen", (d, x) -> startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))))
                    .setNegativeButton("Später", null).show();
        }
    }

    // ------------------------------------------------------------ Bluetooth: Suchen und Auswählen

    @SuppressLint("MissingPermission")
    void suchen() {
        BluetoothLeScanner sc = adapter.getBluetoothLeScanner();
        if (sc == null) { meldung("Bluetooth ist noch nicht bereit. Bitte gleich nochmal tippen."); status("aus", "GLM verbinden"); return; }
        status("wait", "Suche GLM ...");
        gefunden.clear();
        liste = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, new ArrayList<>());
        auswahl = new AlertDialog.Builder(this)
                .setTitle("GLM suchen ...")
                .setAdapter(liste, (d, i) -> { sucheStoppen(); BluetoothDevice g = gefunden.get(i); status("wait", "Verbinde ..."); verbindeMit(g); })
                .setNegativeButton("Abbrechen", (d, x) -> { sucheStoppen(); status("aus", "GLM verbinden"); })
                .setOnCancelListener(d -> { sucheStoppen(); status("aus", "GLM verbinden"); })
                .create();
        auswahl.show();
        suche = new ScanCallback() {
            @Override
            public void onScanResult(int typ, ScanResult r) { gefundenMelden(r); }

            @Override
            public void onBatchScanResults(List<ScanResult> rs) { for (ScanResult r : rs) gefundenMelden(r); }

            @Override
            public void onScanFailed(int code) { meldung("Suche fehlgeschlagen (Fehler " + code + ")."); }
        };
        sucht = true;
        sc.startScan(null, new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), suche);
        haupt.postDelayed(() -> {
            if (sucht && gefunden.isEmpty() && auswahl != null && auswahl.isShowing())
                auswahl.setTitle("Noch kein GLM gefunden. Am GLM Bluetooth einschalten.");
        }, 6000);
        haupt.postDelayed(() -> { if (sucht) { sucheStoppen(); if (auswahl != null && auswahl.isShowing() && gefunden.isEmpty()) { auswahl.dismiss(); status("aus", "GLM verbinden"); meldung("Kein GLM gefunden. Bluetooth am GLM einschalten und die Bosch-App MeasureOn schließen."); } } }, 30000);
    }

    @SuppressLint("MissingPermission")
    void gefundenMelden(ScanResult r) {
        BluetoothDevice g = r.getDevice();
        String name = r.getScanRecord() != null && r.getScanRecord().getDeviceName() != null ? r.getScanRecord().getDeviceName() : g.getName();
        boolean passt = name != null && (name.startsWith("GLM") || name.startsWith("Bosch"));
        if (!passt && r.getScanRecord() != null && r.getScanRecord().getServiceUuids() != null)
            for (android.os.ParcelUuid u : r.getScanRecord().getServiceUuids()) if (DIENST.equals(u.getUuid())) passt = true;
        if (!passt) return;
        String anzeige = (name == null ? "Bosch GLM" : name) + "  (" + g.getAddress() + ")";
        haupt.post(() -> {
            for (BluetoothDevice x : gefunden) if (x.getAddress().equals(g.getAddress())) return;
            gefunden.add(g);
            liste.add(anzeige);
            if (auswahl != null) auswahl.setTitle("Gerät antippen");
        });
    }

    @SuppressLint("MissingPermission")
    void sucheStoppen() {
        if (!sucht) return;
        sucht = false;
        try { adapter.getBluetoothLeScanner().stopScan(suche); } catch (Exception ignored) { }
    }

    // ------------------------------------------------------------ Bluetooth: Verbindung und Messwerte

    @SuppressLint("MissingPermission")
    void verbindeMit(BluetoothDevice g) {
        geraet = g;
        if (gatt != null) { try { gatt.close(); } catch (Exception ignored) { } gatt = null; }
        gatt = g.connectGatt(this, false, rueckruf, BluetoothDevice.TRANSPORT_LE);
    }

    @SuppressLint("MissingPermission")
    void trennenIntern() {
        verbunden = false;
        merkmal = null;
        if (gatt != null) { try { gatt.disconnect(); gatt.close(); } catch (Exception ignored) { } gatt = null; }
    }

    @SuppressLint("MissingPermission")
    String geraeteName() {
        try { return geraet != null && geraet.getName() != null ? geraet.getName() : "GLM"; } catch (Exception e) { return "GLM"; }
    }

    final BluetoothGattCallback rueckruf = new BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int st, int neu) {
            if (g != gatt) return;
            if (neu == BluetoothProfile.STATE_CONNECTED) {
                // Der GLM braucht nach dem Verbinden einen Moment, bevor er seine Dienste nennt
                suchRunden = 0;
                status("wait", "Verbinde ...");
                haupt.postDelayed(() -> { if (g == gatt) g.discoverServices(); }, 700);
            } else if (neu == BluetoothProfile.STATE_DISCONNECTED) {
                boolean war = verbunden;
                verbunden = false;
                merkmal = null;
                if (gewolltGetrennt) return;
                if (versuche < 5 && geraet != null) {
                    versuche++;
                    status("wait", war ? "Verbindung weg ..." : "Verbinde ...");
                    BluetoothDevice d = geraet;
                    haupt.postDelayed(() -> { if (!gewolltGetrennt && !verbunden) verbindeMit(d); }, 1500L * versuche);
                } else {
                    status("aus", "GLM verbinden");
                    meldung("Verbindung zum GLM getrennt. Zum Neuverbinden oben tippen.");
                }
            }
        }

        @SuppressLint("MissingPermission")
        @SuppressWarnings("deprecation")
        @Override
        public void onServicesDiscovered(BluetoothGatt g, int st) {
            BluetoothGattService d = g.getService(DIENST);
            BluetoothGattCharacteristic m = d == null ? null : d.getCharacteristic(MERKMAL);
            if (m == null) m = ersatzMerkmal(g);
            String liste = dienstListe(g);
            js("glmInfo", "Status " + st + ", Dienste: " + liste);
            if (m == null) {
                if (suchRunden < 3) {
                    // Zwischenspeicher von Android leeren und nochmal nachfragen
                    suchRunden++;
                    cacheLeeren(g);
                    haupt.postDelayed(() -> { if (g == gatt) g.discoverServices(); }, 1000L * suchRunden);
                    return;
                }
                meldung("Der GLM nennt keinen Messdienst. Gefunden: " + liste);
                gewolltGetrennt = true;
                trennenIntern();
                status("aus", "GLM verbinden");
                return;
            }
            merkmal = m;
            g.setCharacteristicNotification(m, true);
            BluetoothGattDescriptor b = m.getDescriptor(MELDUNG);
            if (b == null) { startBefehl(g); return; }
            boolean anzeige = (m.getProperties() & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0;
            b.setValue(anzeige ? BluetoothGattDescriptor.ENABLE_INDICATION_VALUE : BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            g.writeDescriptor(b);
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor b, int st) { startBefehl(g); }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int st) {
            if (verbunden) return;
            verbunden = true;
            versuche = 0;
            if (geraet != null) einst.edit().putString("glm", geraet.getAddress()).apply();
            status("ok", geraeteName() + " verbunden");
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] wert) { daten(wert); }

        @SuppressWarnings("deprecation")
        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) { daten(c.getValue()); }
    };

    static boolean standardDienst(UUID u) { return u.toString().endsWith("-0000-1000-8000-00805f9b34fb"); }

    /** Falls der GLM einen anderen Messdienst hat: erstes eigenes Merkmal, das melden und beschrieben werden kann. */
    BluetoothGattCharacteristic ersatzMerkmal(BluetoothGatt g) {
        for (BluetoothGattService s : g.getServices()) {
            if (standardDienst(s.getUuid())) continue;
            for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                int e = c.getProperties();
                boolean meldet = (e & (BluetoothGattCharacteristic.PROPERTY_NOTIFY | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0;
                boolean schreibt = (e & (BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0;
                if (meldet && schreibt) return c;
            }
        }
        return null;
    }

    String dienstListe(BluetoothGatt g) {
        StringBuilder b = new StringBuilder();
        for (BluetoothGattService s : g.getServices()) {
            if (b.length() > 0) b.append(" | ");
            b.append(s.getUuid().toString(), 0, 8);
            for (BluetoothGattCharacteristic c : s.getCharacteristics()) b.append(' ').append(c.getUuid().toString(), 0, 8).append('/').append(c.getProperties());
        }
        return b.length() == 0 ? "keine" : b.toString();
    }

    void cacheLeeren(BluetoothGatt g) {
        try { g.getClass().getMethod("refresh").invoke(g); } catch (Exception ignored) { }
    }

    @SuppressLint("MissingPermission")
    @SuppressWarnings("deprecation")
    void startBefehl(BluetoothGatt g) {
        if (merkmal == null) return;
        merkmal.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        merkmal.setValue(START_BEFEHL);
        if (!g.writeCharacteristic(merkmal)) {
            // Manche Geräte bestätigen das Schreiben nicht, dann gilt die Verbindung trotzdem als fertig
            haupt.postDelayed(() -> rueckruf.onCharacteristicWrite(g, merkmal, 0), 300);
        }
    }

    void daten(byte[] w) {
        if (w == null || w.length == 0) return;
        StringBuilder b = new StringBuilder();
        for (byte x : w) b.append(String.format("%02x", x & 0xff));
        js("glmDaten", b.toString());
    }

    // ------------------------------------------------------------ Kamera und Galerie

    void dateiWaehlen(WebChromeClient.FileChooserParams p) {
        try {
            if (p.isCaptureEnabled()) {
                File ordner = new File(getCacheDir(), "fotos");
                ordner.mkdirs();
                File f = new File(ordner, "Foto_" + System.currentTimeMillis() + ".jpg");
                kameraBild = FileProvider.getUriForFile(this, "de.mmcwerbung.messfoto.dateien", f);
                Intent k = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
                k.putExtra(MediaStore.EXTRA_OUTPUT, kameraBild);
                k.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivityForResult(k, DATEI);
            } else {
                Intent a = new Intent(Intent.ACTION_GET_CONTENT);
                a.addCategory(Intent.CATEGORY_OPENABLE);
                a.setType("image/*");
                a.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, p.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE);
                startActivityForResult(Intent.createChooser(a, "Fotos auswählen"), DATEI);
            }
        } catch (Exception e) {
            meldung("Kamera oder Galerie ließ sich nicht öffnen: " + e.getMessage());
            dateiRueckruf.onReceiveValue(null);
            dateiRueckruf = null;
        }
    }

    @Override
    protected void onActivityResult(int anfrage, int ergebnis, Intent daten) {
        if (anfrage == BT_AN) {
            if (ergebnis == RESULT_OK) verbindenStarten(); else status("aus", "GLM verbinden");
            return;
        }
        if (anfrage != DATEI || dateiRueckruf == null) { super.onActivityResult(anfrage, ergebnis, daten); return; }
        Uri[] dateien = null;
        if (ergebnis == RESULT_OK) {
            if (daten != null && daten.getClipData() != null) {
                ClipData c = daten.getClipData();
                dateien = new Uri[c.getItemCount()];
                for (int i = 0; i < c.getItemCount(); i++) dateien[i] = c.getItemAt(i).getUri();
            } else if (daten != null && daten.getData() != null) {
                dateien = new Uri[]{daten.getData()};
            } else if (kameraBild != null) {
                dateien = new Uri[]{kameraBild};
            }
        }
        kameraBild = null;
        dateiRueckruf.onReceiveValue(dateien);
        dateiRueckruf = null;
    }

    // ------------------------------------------------------------ Speichern und Teilen

    void speichernUndTeilen(String base64, String name, String mime) {
        try {
            byte[] inhalt = Base64.decode(base64, Base64.DEFAULT);
            String n = name == null || name.isEmpty() ? "Messfoto" : name.replaceAll("[\\\\/:*?\"<>|]", "_");
            boolean bild = mime != null && mime.startsWith("image/");

            // 1. Dauerhaft speichern: Bilder in die Galerie, PDF und Tabelle in Downloads, jeweils Ordner "MMC Messfoto"
            ContentValues werte = new ContentValues();
            werte.put(MediaStore.MediaColumns.DISPLAY_NAME, n);
            werte.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            werte.put(MediaStore.MediaColumns.RELATIVE_PATH, (bild ? Environment.DIRECTORY_PICTURES : Environment.DIRECTORY_DOWNLOADS) + "/MMC Messfoto");
            Uri ablage = getContentResolver().insert(bild ? MediaStore.Images.Media.EXTERNAL_CONTENT_URI : MediaStore.Downloads.EXTERNAL_CONTENT_URI, werte);
            if (ablage != null) try (OutputStream aus = getContentResolver().openOutputStream(ablage)) { aus.write(inhalt); }
            meldung("Gespeichert: " + n + (bild ? " (Galerie, Ordner MMC Messfoto)" : " (Downloads, Ordner MMC Messfoto)"));

            // 2. Zum Teilen anbieten (WhatsApp, Mail usw.)
            File ordner = new File(getCacheDir(), "teilen");
            ordner.mkdirs();
            File[] alt = ordner.listFiles();
            if (alt != null) for (File f : alt) f.delete();
            File ziel = new File(ordner, n);
            try (FileOutputStream aus = new FileOutputStream(ziel)) { aus.write(inhalt); }
            Uri u = FileProvider.getUriForFile(this, "de.mmcwerbung.messfoto.dateien", ziel);
            Intent t = new Intent(Intent.ACTION_SEND);
            t.setType(mime == null ? "application/octet-stream" : mime);
            t.putExtra(Intent.EXTRA_STREAM, u);
            t.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            haupt.post(() -> startActivity(Intent.createChooser(t, "Teilen mit")));
        } catch (Exception e) {
            meldung("Speichern ging nicht: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------ Update über GitHub

    static int[] zahlen(String v) {
        int[] z = new int[3];
        String[] t = v.trim().split("\\.");
        for (int i = 0; i < 3 && i < t.length; i++) try { z[i] = Integer.parseInt(t[i].replaceAll("\\D", "")); } catch (Exception ignored) { }
        return z;
    }

    static boolean neuer(String a, String b) {
        int[] x = zahlen(a), y = zahlen(b);
        for (int i = 0; i < 3; i++) if (x[i] != y[i]) return x[i] > y[i];
        return false;
    }

    /** Liest die Versionsdatei auf GitHub. manuell = true zeigt auch "Du hast schon die neueste Version". */
    void updatePruefen(boolean manuell) {
        if (updateLaeuft) return;
        if (manuell) meldung("Suche nach Updates ...");
        new Thread(() -> {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(UPDATE_INFO + "?t=" + System.currentTimeMillis()).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                c.setUseCaches(false);
                if (c.getResponseCode() != 200) { if (manuell) meldung("Update-Prüfung ging nicht (GitHub meldet " + c.getResponseCode() + ")."); return; }
                String text;
                try (InputStream ein = c.getInputStream()) { java.io.ByteArrayOutputStream p = new java.io.ByteArrayOutputStream(); byte[] b = new byte[4096]; int n; while ((n = ein.read(b)) > 0) p.write(b, 0, n); text = p.toString("UTF-8"); }
                Matcher m = Pattern.compile("(\\d+\\.\\d+\\.\\d+)").matcher(text);
                if (!m.find()) return;
                String neu = m.group(1), alt = version();
                if (neuer(neu, alt)) haupt.post(() -> new AlertDialog.Builder(this)
                        .setTitle("Update verfügbar")
                        .setMessage("MMC Messfoto " + neu + " ist da (installiert ist " + alt + "). Jetzt laden und installieren? Deine Projekte bleiben erhalten.")
                        .setPositiveButton("Installieren", (d, x) -> { updateLaeuft = true; new Thread(this::updateLaden).start(); })
                        .setNegativeButton("Später", null).show());
                else if (manuell) meldung("Du hast schon die neueste Version (" + alt + ").");
            } catch (Exception e) {
                if (manuell) meldung("Keine Verbindung zu GitHub: " + e.getMessage());
            } finally {
                if (c != null) c.disconnect();
            }
        }).start();
    }

    void updateLaden() {
        HttpURLConnection c = null;
        try {
            meldung("Update wird geladen ...");
            c = (HttpURLConnection) new URL(UPDATE_APK + "?t=" + System.currentTimeMillis()).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(120000);
            c.setUseCaches(false);
            if (c.getResponseCode() != 200) { meldung("Update ließ sich nicht laden (Fehler " + c.getResponseCode() + ")."); return; }
            long laenge = c.getContentLengthLong();
            PackageInstaller pi = getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams sp = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            sp.setAppPackageName(getPackageName());
            if (laenge > 0) sp.setSize(laenge);
            int id = pi.createSession(sp);
            try (PackageInstaller.Session ses = pi.openSession(id)) {
                try (OutputStream aus = ses.openWrite("MMC_Messfoto.apk", 0, laenge > 0 ? laenge : -1);
                     InputStream ein = c.getInputStream()) {
                    byte[] puffer = new byte[65536];
                    int n;
                    while ((n = ein.read(puffer)) > 0) aus.write(puffer, 0, n);
                    ses.fsync(aus);
                }
                Intent zurueck = new Intent(this, MainActivity.class).setAction(INSTALL_AKTION).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
                int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                ses.commit(PendingIntent.getActivity(this, 7, zurueck, flags).getIntentSender());
            }
        } catch (Exception e) {
            meldung("Update ging nicht: " + e.getMessage());
        } finally {
            if (c != null) c.disconnect();
            updateLaeuft = false;
        }
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (i != null && INSTALL_AKTION.equals(i.getAction())) installStatus(i);
    }

    @SuppressWarnings("deprecation")
    void installStatus(Intent i) {
        int st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -999);
        if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent bestaetigen = i.getParcelableExtra(Intent.EXTRA_INTENT);
            if (bestaetigen != null) try { startActivity(bestaetigen); } catch (Exception e) { meldung("Installation ließ sich nicht starten."); }
        } else if (st == PackageInstaller.STATUS_SUCCESS) {
            meldung("MMC Messfoto ist aktualisiert.");
        } else if (st != PackageInstaller.STATUS_FAILURE_ABORTED) {
            String text = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            meldung("Update nicht installiert" + (text != null ? ": " + text : "."));
        }
    }

    // ------------------------------------------------------------ Lebenszyklus

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("window.appZurueck?window.appZurueck():false", r -> { if (!"true".equals(r)) MainActivity.super.onBackPressed(); });
    }

    @Override
    protected void onSaveInstanceState(Bundle s) {
        super.onSaveInstanceState(s);
        web.saveState(s);
    }

    @Override
    protected void onDestroy() {
        gewolltGetrennt = true;
        sucheStoppen();
        trennenIntern();
        super.onDestroy();
    }
}
