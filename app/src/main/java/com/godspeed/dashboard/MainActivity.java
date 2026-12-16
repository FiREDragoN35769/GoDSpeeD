package com.godspeed.dashboard;

import android.Manifest;
import android.app.*;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.pm.PackageManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.widget.Toast;
import android.location.*;
import android.os.*;
import android.webkit.*;
import android.view.WindowManager;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

public class MainActivity extends Activity {
    private WebView web;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private LocationManager lm;
    private LocationListener listener;
    private BluetoothSocket socket;
    private BluetoothGatt gatt;
    private volatile BluetoothGattCharacteristic writer;
    private volatile boolean bleReady;
    private BluetoothLeScanner scanner;
    private ScanCallback scan;
    private Runnable afterPermission;
    private volatile int generation;
    private final UUID spp = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb");
    private final UUID cccd = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        web = new WebView(this); setContentView(web);
        WebSettings s=web.getSettings(); s.setJavaScriptEnabled(true); s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false); s.setAllowContentAccess(false); s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        web.setWebViewClient(new WebViewClient(){@Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r){return true;} });
        web.addJavascriptInterface(new Bridge(),"GoDSpeeDNative");
        web.loadUrl("file:///android_asset/index.html");
    }
    private void js(String code) { ui.post(() -> {if(web!=null) web.evaluateJavascript(code,null);}); }
    private void status(String msg) {js("nativeError("+JSONObject.quote(msg)+")");}
    private void diagnostic(String text) {js("nativeAdapterDiagnostic("+JSONObject.quote(text)+")");}
    private String deviceName(BluetoothDevice d) { String name=d.getName(); return name==null?"Unnamed":name; }
    private boolean isA30M(BluetoothDevice d) { return deviceName(d).toUpperCase(Locale.ROOT).startsWith("A30M"); }
    // Known serial/UART services; never guess at an unknown A30M vendor characteristic.
    private static final Set<UUID> UART_SERVICES=new HashSet<>(Arrays.asList(
        UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb"),
        UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb"),
        UUID.fromString("000018f0-0000-1000-8000-00805f9b34fb"),
        UUID.fromString("e7810a71-73ae-499d-8c15-faa9aef0c3f2"),
        UUID.fromString("49535343-fe7d-4ae5-8fa9-9fafd205e455"),
        UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")));
    private static final UUID NUS=UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e");
    private static final UUID NUS_RX=UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e");
    private static final UUID NUS_TX=UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e");
    private void perms(String[] names, Runnable action) {
        ArrayList<String> need=new ArrayList<>(); for(String p:names) if(checkSelfPermission(p)!=PackageManager.PERMISSION_GRANTED) need.add(p);
        if(need.isEmpty()) action.run(); else {afterPermission=action;requestPermissions(need.toArray(new String[0]),42);}
    }
    @Override public void onRequestPermissionsResult(int r,String[] p,int[] grants){super.onRequestPermissionsResult(r,p,grants);if(r==42){Runnable a=afterPermission;afterPermission=null;boolean ok=grants.length>0;for(int x:grants)ok &= x==PackageManager.PERMISSION_GRANTED;if(ok&&a!=null)a.run();else status("Permission denied");}}
    private String[] btPerms(boolean ble){if(Build.VERSION.SDK_INT>=31)return ble?new String[]{Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT}:new String[]{Manifest.permission.BLUETOOTH_CONNECT};return ble?new String[]{Manifest.permission.ACCESS_FINE_LOCATION}:new String[0];}
    private BluetoothAdapter adapter(){BluetoothManager m=(BluetoothManager)getSystemService(BLUETOOTH_SERVICE);return m==null?null:m.getAdapter();}
    private void stopScan(){if(scanner!=null&&scan!=null)try{scanner.stopScan(scan);}catch(Exception ignored){}scan=null;scanner=null;}
    private void stop(){generation++;stopScan();if(lm!=null&&listener!=null)lm.removeUpdates(listener);listener=null;if(gatt!=null){try{gatt.disconnect();gatt.close();}catch(Exception ignored){}gatt=null;}writer=null;bleReady=false;if(socket!=null){try{socket.close();}catch(Exception ignored){}socket=null;}}
    private void choose(boolean ble){
        stop(); final int token=generation;
        try{BluetoothAdapter a=adapter();if(a==null||!a.isEnabled()){status("Enable Bluetooth in Android settings");return;}
        ArrayList<BluetoothDevice> devices=new ArrayList<>(a.getBondedDevices());
        HashSet<String> advertised=new HashSet<>();
        if(!ble){Collections.sort(devices,(x,y)->Integer.compare(isA30M(x)?0:1,isA30M(y)?0:1));showDevices(devices,false,token);return;}
        scanner=a.getBluetoothLeScanner();if(scanner==null){status("BLE scanning unavailable");return;}
        scan=new ScanCallback(){@Override public void onScanResult(int t,ScanResult r){ui.post(()->{if(token==generation&&scan!=null){BluetoothDevice d=r.getDevice();advertised.add(d.getAddress());if(!devices.contains(d))devices.add(d);}});}@Override public void onScanFailed(int e){if(token==generation){stopScan();status("BLE scan failed: "+e);}}};
        scanner.startScan(scan);js("setStatus('Scanning BLE…','connecting')");
        ui.postDelayed(()->{if(token==generation&&scan!=null){stopScan();Collections.sort(devices,(x,y)->Integer.compare(isA30M(x)?0:advertised.contains(x.getAddress())?1:2,isA30M(y)?0:advertised.contains(y.getAddress())?1:2));showDevices(devices,true,token);}},4500);
        }catch(Exception e){status(e.toString());}
    }
    private void showDevices(ArrayList<BluetoothDevice> d,boolean ble,int token){if(d.isEmpty()){status("No devices found; check adapter power and pairing");return;}String[] names=new String[d.size()];for(int i=0;i<d.size();i++){BluetoothDevice x=d.get(i);names[i]=deviceName(x)+(isA30M(x)?" · XTOOL A30M":"")+"\n"+x.getAddress();}new AlertDialog.Builder(this).setTitle(ble?"Choose BLE OBD-II":"Choose paired OBD-II").setItems(names,(dlg,i)->{if(token==generation){BluetoothDevice chosen=d.get(i);if(isA30M(chosen))diagnostic("XTOOL A30M selected: "+deviceName(chosen)+" (testing standard serial compatibility)");if(ble)connectBle(chosen,token);else connectClassic(chosen,token);}}).setOnCancelListener(dlg->{if(token==generation)status("Connection cancelled");}).show();}
    private void connectClassic(BluetoothDevice d,int token){new Thread(()->{BluetoothSocket local=null;try{local=d.createRfcommSocketToServiceRecord(spp);final BluetoothSocket connection=local;ui.post(()->{if(token==generation)socket=connection;else try{connection.close();}catch(Exception ignored){}});local.connect();if(token!=generation){local.close();return;}js("nativeReady('paired',"+JSONObject.quote(d.getName()==null?"OBD-II":d.getName())+")");InputStream in=local.getInputStream();byte[] buf=new byte[1024];int n;while((n=in.read(buf))!=-1&&token==generation)js("nativeData("+JSONObject.quote(new String(buf,0,n,StandardCharsets.US_ASCII))+")");if(token==generation)status("Bluetooth disconnected");}catch(Exception e){if(token==generation)status(e.toString());}finally{if(local!=null)try{local.close();}catch(Exception ignored){}}}).start();}
    private void connectBle(BluetoothDevice d,int token) {
        try {
            final boolean a30m=isA30M(d);
            final String name=deviceName(d);
            final BluetoothGattCallback callback=new BluetoothGattCallback() {
                private BluetoothGattCharacteristic notifier;
                private boolean ready;
                @Override public void onConnectionStateChange(BluetoothGatt g,int st,int ns) {
                    if(token!=generation)return;
                    if(st==BluetoothGatt.GATT_SUCCESS&&ns==BluetoothProfile.STATE_CONNECTED) {
                        if(a30m)diagnostic("A30M BLE connected; discovering GATT services");
                        if(!g.discoverServices())status("BLE service discovery could not start");
                    } else status("BLE disconnected: "+st);
                }
                private boolean canWrite(BluetoothGattCharacteristic c) {
                    return c!=null&&(c.getProperties()&(BluetoothGattCharacteristic.PROPERTY_WRITE|BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE))!=0;
                }
                private boolean canNotify(BluetoothGattCharacteristic c) {
                    return c!=null&&(c.getProperties()&(BluetoothGattCharacteristic.PROPERTY_NOTIFY|BluetoothGattCharacteristic.PROPERTY_INDICATE))!=0&&c.getDescriptor(cccd)!=null;
                }
                @Override public void onServicesDiscovered(BluetoothGatt g,int st) {
                    if(token!=generation)return;
                    if(st!=BluetoothGatt.GATT_SUCCESS){status("BLE services unavailable: "+st);return;}
                    if(a30m) {
                        // Only report UUIDs and properties, not unrelated characteristic values.
                        for(BluetoothGattService svc:g.getServices()) {
                            diagnostic("Service "+svc.getUuid());
                            for(BluetoothGattCharacteristic c:svc.getCharacteristics())
                                diagnostic("  Characteristic "+c.getUuid()+" flags=0x"+Integer.toHexString(c.getProperties()));
                        }
                    }
                    // Prefer known UART services for all devices. A30M must NOT fall back to arbitrary vendor services.
                    for(int pass=0;pass<(a30m?1:2)&&writer==null;pass++) {
                        for(BluetoothGattService svc:g.getServices()){
                            if(pass==0&&!UART_SERVICES.contains(svc.getUuid()))continue;
                            BluetoothGattCharacteristic w=null,n=null;
                            if(NUS.equals(svc.getUuid())){
                                w=svc.getCharacteristic(NUS_RX);n=svc.getCharacteristic(NUS_TX);
                            } else {
                                for(BluetoothGattCharacteristic c:svc.getCharacteristics()){
                                    if(w==null&&canWrite(c))w=c;
                                    if(n==null&&canNotify(c))n=c;
                                }
                            }
                            if(canWrite(w)&&canNotify(n)){writer=w;notifier=n;break;}
                        }
                    }
                    if(writer==null||notifier==null){
                        status(a30m?"A30M uses an unrecognized BLE profile. Share the adapter log to identify its protocol.":"No compatible BLE UART service");
                        return;
                    }
                    if(a30m)diagnostic("Selected UART: write "+writer.getUuid()+", notify "+notifier.getUuid());
                    if(!g.setCharacteristicNotification(notifier,true)){status("Cannot enable BLE notifications");return;}
                    BluetoothGattDescriptor desc=notifier.getDescriptor(cccd);
                    byte[] value=(notifier.getProperties()&BluetoothGattCharacteristic.PROPERTY_NOTIFY)!=0?BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE:BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
                    boolean accepted;
                    if(Build.VERSION.SDK_INT>=33)accepted=g.writeDescriptor(desc,value)==BluetoothStatusCodes.SUCCESS;
                    else {desc.setValue(value);accepted=g.writeDescriptor(desc);}
                    if(!accepted)status("Cannot configure BLE notifications");
                }
                @Override public void onDescriptorWrite(BluetoothGatt g,BluetoothGattDescriptor d,int st) {
                    if(token!=generation||notifier==null||!cccd.equals(d.getUuid())||!notifier.equals(d.getCharacteristic())||ready)return;
                    if(st==BluetoothGatt.GATT_SUCCESS){
                        ready=true;bleReady=true;js("nativeReady('ble',"+JSONObject.quote(name)+")");
                    } else status("BLE notifications failed: "+st);
                }
                @Override public void onCharacteristicWrite(BluetoothGatt g,BluetoothGattCharacteristic c,int st) {
                    if(token==generation&&st!=BluetoothGatt.GATT_SUCCESS)status("BLE write error: "+st);
                }
                private void receive(BluetoothGattCharacteristic c, byte[] data) {
                    if(token==generation&&ready&&notifier!=null&&notifier.equals(c)&&data!=null)
                        js("nativeData("+JSONObject.quote(new String(data,StandardCharsets.US_ASCII))+")");
                }
                @Override public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c) {
                    receive(c,c.getValue());
                }
                @Override public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c,byte[] data) {
                    receive(c,data);
                }
            };
            gatt=d.connectGatt(this,false,callback,BluetoothDevice.TRANSPORT_LE);
            if(gatt==null){status("Unable to open BLE connection");return;}
            ui.postDelayed(()->{if(token==generation&&!bleReady)status("BLE connection/notification setup timed out");},15000);
        }catch(Exception e){status(e.toString());}
    }
    private void gps(){stop();try{lm=(LocationManager)getSystemService(LOCATION_SERVICE);listener=new LocationListener(){@Override public void onLocationChanged(Location l){js("nativeGps("+(l.hasSpeed()?l.getSpeed()*3.6:0)+")");}@Override public void onProviderDisabled(String p){status("GPS disabled");}@Override public void onProviderEnabled(String p){}@Override public void onStatusChanged(String p,int s,Bundle b){}};lm.requestLocationUpdates(LocationManager.GPS_PROVIDER,500,0,listener);js("setStatus('Acquiring GPS…','connecting')");}catch(Exception e){status(e.toString());}}
    private class Bridge {
        @JavascriptInterface public void connect(String type){ui.post(()->{if(type.equals("gps"))perms(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,Manifest.permission.ACCESS_COARSE_LOCATION},()->gps());else perms(btPerms(type.equals("ble")),()->choose(type.equals("ble")));});}
        @JavascriptInterface public void copyDiagnostics(String report){ui.post(()->{
            ClipboardManager clipboard=(ClipboardManager)getSystemService(CLIPBOARD_SERVICE);
            if(clipboard!=null){clipboard.setPrimaryClip(ClipData.newPlainText("GoDSpeeD adapter log",report));Toast.makeText(MainActivity.this,"Adapter log copied",Toast.LENGTH_SHORT).show();}
        });}
        @JavascriptInterface public void disconnect(){ui.post(()->stop());}
        @JavascriptInterface public void send(String value){byte[] b=value.getBytes(StandardCharsets.US_ASCII);ui.post(()->{try{if(gatt!=null&&writer!=null){int p=writer.getProperties();int type=(p&BluetoothGattCharacteristic.PROPERTY_WRITE)!=0?BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT:BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;boolean accepted;if(Build.VERSION.SDK_INT>=33)accepted=gatt.writeCharacteristic(writer,b,type)==BluetoothStatusCodes.SUCCESS;else{writer.setWriteType(type);writer.setValue(b);accepted=gatt.writeCharacteristic(writer);}if(!accepted)status("BLE write failed");}else if(socket!=null){BluetoothSocket target=socket;new Thread(()->{try{target.getOutputStream().write(b);target.getOutputStream().flush();}catch(Exception e){status(e.toString());}}).start();}else status("Adapter not connected");}catch(Exception e){status(e.toString());}});}
    }
    @Override protected void onDestroy(){stop();if(web!=null){web.removeJavascriptInterface("GoDSpeeDNative");web.destroy();web=null;}super.onDestroy();}
}
