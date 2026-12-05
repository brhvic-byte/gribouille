package fr.gribouille;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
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
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.widget.ArrayAdapter;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.UUID;

/** Gribouille dans une WebView, avec un pont Bluetooth LE : la WebView n'a pas le Bluetooth web. */
@SuppressLint({"MissingPermission", "SetJavaScriptEnabled"}) // permissions demandées dans pick() avant tout appel
public class MainActivity extends Activity {
    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    final Handler ui = new Handler(Looper.getMainLooper());
    final ArrayList<BluetoothDevice> found = new ArrayList<>();
    WebView web;
    BluetoothAdapter adapter;
    BluetoothGatt gatt;
    ScanCallback scan;
    // Ids des promesses JS en attente (0 = aucune). Tout l'état est touché sur le thread UI uniquement.
    int pickId, connectId, opId, mtu = 23, wOff;
    byte[] wData;
    BluetoothGattCharacteristic wChar;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(0xff2f4fc9);
        BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        adapter = bm == null ? null : bm.getAdapter();
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.addJavascriptInterface(new Bridge(), "AndroidBle");
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);
    }

    @Override protected void onDestroy() {
        if (gatt != null) gatt.close();
        super.onDestroy();
    }

    void js(String code) { ui.post(() -> web.evaluateJavascript(code, null)); }

    void done(int id, boolean ok, String v) {
        if (id != 0) js("__bleDone(" + id + "," + ok + "," + JSONObject.quote(v) + ")");
    }

    String[] perms() {
        return Build.VERSION.SDK_INT >= 31
                ? new String[]{"android.permission.BLUETOOTH_SCAN", "android.permission.BLUETOOTH_CONNECT"}
                : new String[]{"android.permission.ACCESS_FINE_LOCATION"};
    }

    boolean granted() {
        for (String p : perms()) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    @Override public void onRequestPermissionsResult(int rc, String[] p, int[] r) {
        if (granted()) startPick();
        else { done(pickId, false, "autorisation Bluetooth refusée"); pickId = 0; }
    }

    void startPick() {
        if (adapter == null) { done(pickId, false, "pas de Bluetooth sur ce téléphone"); pickId = 0; return; }
        if (!adapter.isEnabled()) {
            startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE));
            done(pickId, false, "active le Bluetooth puis réessaie"); pickId = 0; return;
        }
        found.clear();
        ArrayAdapter<String> names = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1);
        scan = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult r) {
                BluetoothDevice d = r.getDevice();
                String n = d.getName();
                ui.post(() -> { if (n != null && !found.contains(d)) { found.add(d); names.add(n); } });
            }
        };
        adapter.getBluetoothLeScanner().startScan(scan);
        new AlertDialog.Builder(this)
                .setTitle("Choisis ton imprimante")
                .setAdapter(names, (di, i) -> {
                    BluetoothDevice d = found.get(i);
                    try {
                        done(pickId, true, new JSONObject().put("name", d.getName()).put("address", d.getAddress()).toString());
                    } catch (Exception e) { done(pickId, false, e.toString()); }
                    pickId = 0;
                })
                .setNegativeButton("Annuler", null)
                .setOnDismissListener(di -> {
                    BluetoothLeScanner s = adapter.getBluetoothLeScanner();
                    if (s != null) s.stopScan(scan);
                    done(pickId, false, "cancel"); // no-op si un appareil a été choisi
                    pickId = 0;
                })
                .show();
    }

    final BluetoothGattCallback cb = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
            ui.post(() -> {
                if (state == BluetoothProfile.STATE_CONNECTED) { if (!g.requestMtu(247)) g.discoverServices(); return; }
                if (state != BluetoothProfile.STATE_DISCONNECTED) return;
                g.close();
                if (gatt == g) gatt = null;
                done(connectId, false, "connexion impossible"); connectId = 0;
                done(opId, false, "l'imprimante s'est déconnectée"); opId = 0;
                js("__bleDisc()");
            });
        }

        @Override public void onMtuChanged(BluetoothGatt g, int m, int status) {
            ui.post(() -> { if (status == BluetoothGatt.GATT_SUCCESS) mtu = m; g.discoverServices(); });
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            ui.post(() -> {
                try {
                    JSONArray out = new JSONArray();
                    for (BluetoothGattService s : g.getServices()) {
                        JSONArray cs = new JSONArray();
                        for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                            int p = c.getProperties();
                            cs.put(new JSONObject().put("uuid", c.getUuid().toString()).put("props", new JSONObject()
                                    .put("write", (p & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0)
                                    .put("writeWithoutResponse", (p & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
                                    .put("notify", (p & (BluetoothGattCharacteristic.PROPERTY_NOTIFY | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0)));
                        }
                        out.put(new JSONObject().put("uuid", s.getUuid().toString()).put("chars", cs));
                    }
                    done(connectId, true, out.toString());
                } catch (Exception e) { done(connectId, false, e.toString()); }
                connectId = 0;
            });
        }

        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            ui.post(() -> {
                if (status != BluetoothGatt.GATT_SUCCESS) { done(opId, false, "écriture refusée (" + status + ")"); opId = 0; }
                else if (wOff < wData.length) sendChunk();
                else { done(opId, true, ""); opId = 0; }
            });
        }

        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            ui.post(() -> { done(opId, true, ""); opId = 0; });
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] v) { notifyJs(c, v); } // Android 13+

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) { notifyJs(c, c.getValue()); } // Android 12 et avant
    };

    void notifyJs(BluetoothGattCharacteristic c, byte[] v) {
        js("__bleNotify('" + c.getUuid() + "','" + Base64.encodeToString(v, Base64.NO_WRAP) + "')");
    }

    BluetoothGattCharacteristic find(String svc, String chr) {
        BluetoothGattService s = gatt == null ? null : gatt.getService(UUID.fromString(svc));
        return s == null ? null : s.getCharacteristic(UUID.fromString(chr));
    }

    // Découpe à la taille du MTU : ces imprimantes lisent un flux d'octets, la coupure ne les gêne pas.
    void sendChunk() {
        int n = Math.min(mtu - 3, wData.length - wOff);
        wChar.setValue(Arrays.copyOfRange(wData, wOff, wOff + n));
        wOff += n;
        if (gatt == null || !gatt.writeCharacteristic(wChar)) { done(opId, false, "écriture refusée"); opId = 0; }
    }

    /** Appelé depuis le JS (index.html, bloc « Appli Android »). Chaque appel répond par __bleDone(id, ok, valeur). */
    class Bridge {
        @JavascriptInterface public boolean available() { return adapter != null && adapter.isEnabled(); }

        @JavascriptInterface public void pick(int id) {
            ui.post(() -> { pickId = id; if (granted()) startPick(); else requestPermissions(perms(), 1); });
        }

        @JavascriptInterface public void connect(int id, String address) {
            ui.post(() -> {
                if (gatt != null) gatt.close();
                connectId = id;
                mtu = 23;
                gatt = adapter.getRemoteDevice(address).connectGatt(MainActivity.this, false, cb, BluetoothDevice.TRANSPORT_LE);
            });
        }

        @JavascriptInterface public void write(int id, String svc, String chr, String b64, boolean noResponse) {
            ui.post(() -> {
                BluetoothGattCharacteristic c = find(svc, chr);
                if (c == null) { done(id, false, "canal introuvable"); return; }
                c.setWriteType(noResponse ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                opId = id; wChar = c; wData = Base64.decode(b64, Base64.DEFAULT); wOff = 0;
                sendChunk();
            });
        }

        @JavascriptInterface public void listen(int id, String svc, String chr) {
            ui.post(() -> {
                BluetoothGattCharacteristic c = find(svc, chr);
                if (c == null) { done(id, false, "canal introuvable"); return; }
                gatt.setCharacteristicNotification(c, true);
                BluetoothGattDescriptor d = c.getDescriptor(CCCD);
                if (d == null) { done(id, true, ""); return; }
                d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                opId = id;
                if (!gatt.writeDescriptor(d)) { opId = 0; done(id, false, "notifications refusées"); }
            });
        }

        @JavascriptInterface public void disconnect() { ui.post(() -> { if (gatt != null) gatt.disconnect(); }); }
    }
}
