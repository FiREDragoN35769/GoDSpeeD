package com.godspeed.dashboard;

import android.Manifest;
import android.app.*;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.pm.PackageManager;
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
    private BluetoothGattCharacteristic writer;
    private BluetoothLeScanner scanner;
    private ScanCallback scan;
    private Runnable afterPermission;
    private int generation;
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
    private void perms(String[] names, Runnable action) {
        ArrayList<String> need=new ArrayList<>(); for(String p:names) if(checkSelfPermission(p)!=PackageManager.PERMISSION_GRANTED) need.add(p);
        if(need.isEmpty()) action.run(); else {afterPermission=action;requestPermissions(need.toArray(new String[0]),42);}
    }
    @Override public void onRequestPermissionsResult(int r,String[] p,int[] grants){super.onRequestPermissionsResult(r,p,grants);if(r==42){Runnable a=afterPermission;afterPermission=null;boolean ok=grants.length>0;for(int x:grants)ok &= x==PackageManager.PERMISSION_GRANTED;if(ok&&a!=null)a.run();else status("Permission denied");}}
    private String[] btPerms(boolean ble){if(Build.VERSION.SDK_INT>=31)return ble?new String[]{Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT}:new String[]{Manifest.permission.BLUETOOTH_CONNECT};return ble?new String[]{Manifest.permission.ACCESS_FINE_LOCATION}:new String[0];}
    private BluetoothAdapter adapter(){BluetoothManager m=(BluetoothManager)getSystemService(BLUETOOTH_SERVICE);return m==null?null:m.getAdapter();}
    private void stopScan(){if(scanner!=null&&scan!=null)try{scanner.stopScan(scan);}catch(Exception ignored){}scan=null;scanner=null;}
    private void stop(){generation++;stopScan();if(lm!=null&&listener!=null)lm.removeUpdates(listener);listener=null;if(gatt!=null){try{gatt.disconnect();gatt.close();}catch(Exception ignored){}gatt=null;}writer=null;if(socket!=null){try{socket.close();}catch(Exception ignored){}socket=null;}}
    private void choose(boolean ble){
        stop(); final int token=generation;
        try{BluetoothAdapter a=adapter();if(a==null||!a.isEnabled()){status("Enable Bluetooth in Android settings");return;}
        ArrayList<BluetoothDevice> devices=new ArrayList<>(a.getBondedDevices());
        if(!ble){showDevices(devices,false,token);return;}
        scanner=a.getBluetoothLeScanner();if(scanner==null){status("BLE scanning unavailable");return;}
        scan=new ScanCallback(){@Override public void onScanResult(int t,ScanResult r){if(token==generation&&!devices.contains(r.getDevice()))devices.add(r.getDevice());}@Override public void onScanFailed(int e){if(token==generation){stopScan();status("BLE scan failed: "+e);}}};
        scanner.startScan(scan);js("setStatus('Scanning BLE…','connecting')");
        ui.postDelayed(()->{if(token==generation&&scan!=null){stopScan();showDevices(devices,true,token);}},4500);
        }catch(Exception e){status(e.toString());}
    }
    private void showDevices(ArrayList<BluetoothDevice> d,boolean ble,int token){if(d.isEmpty()){status("No devices found; check adapter power and pairing");return;}String[] names=new String[d.size()];for(int i=0;i<d.size();i++){BluetoothDevice x=d.get(i);names[i]=(x.getName()==null?"Unnamed":x.getName())+"\n"+x.getAddress();}new AlertDialog.Builder(this).setTitle(ble?"Choose BLE OBD-II":"Choose paired OBD-II").setItems(names,(dlg,i)->{if(token==generation){if(ble)connectBle(d.get(i),token);else connectClassic(d.get(i),token);}}).setOnCancelListener(dlg->{if(token==generation)status("Connection cancelled");}).show();}
    private void connectClassic(BluetoothDevice d,int token){new Thread(()->{BluetoothSocket local=null;try{local=d.createRfcommSocketToServiceRecord(spp);final BluetoothSocket connection=local;ui.post(()->{if(token==generation)socket=connection;else try{connection.close();}catch(Exception ignored){}});local.connect();if(token!=generation){local.close();return;}js("nativeReady('paired',"+JSONObject.quote(d.getName()==null?"OBD-II":d.getName())+")");InputStream in=local.getInputStream();byte[] buf=new byte[1024];int n;while((n=in.read(buf))!=-1&&token==generation)js("nativeData("+JSONObject.quote(new String(buf,0,n,StandardCharsets.US_ASCII))+")");if(token==generation)status("Bluetooth disconnected");}catch(Exception e){if(token==generation)status(e.toString());}finally{if(local!=null)try{local.close();}catch(Exception ignored){}}}).start();}
    private void connectBle(BluetoothDevice d,int token){try{gatt=d.connectGatt(this,false,new BluetoothGattCallback(){
        private BluetoothGattCharacteristic notifier;
        @Override public void onConnectionStateChange(BluetoothGatt g,int st,int ns){if(token!=generation)return;if(st==BluetoothGatt.GATT_SUCCESS&&ns==BluetoothProfile.STATE_CONNECTED)g.discoverServices();else status("BLE disconnected: "+st);}
        @Override public void onServicesDiscovered(BluetoothGatt g,int st){if(token!=generation)return;if(st!=BluetoothGatt.GATT_SUCCESS){status("BLE services unavailable");return;}for(BluetoothGattService svc:g.getServices()){BluetoothGattCharacteristic w=null,n=null;for(BluetoothGattCharacteristic c:svc.getCharacteristics()){int p=c.getProperties();if(w==null&&(p&(BluetoothGattCharacteristic.PROPERTY_WRITE|BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE))!=0)w=c;if(n==null&&(p&(BluetoothGattCharacteristic.PROPERTY_NOTIFY|BluetoothGattCharacteristic.PROPERTY_INDICATE))!=0)n=c;}if(w!=null&&n!=null){writer=w;notifier=n;break;}}if(writer==null||notifier==null){status("No compatible BLE UART service");return;}if(!g.setCharacteristicNotification(notifier,true)){status("Cannot enable BLE notifications");return;}BluetoothGattDescriptor desc=notifier.getDescriptor(cccd);if(desc==null){status("BLE notification descriptor missing");return;}desc.setValue((notifier.getProperties()&BluetoothGattCharacteristic.PROPERTY_NOTIFY)!=0?BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE:BluetoothGattDescriptor.ENABLE_INDICATION_VALUE);if(!g.writeDescriptor(desc))status("Cannot configure BLE notifications");}
        @Override public void onDescriptorWrite(BluetoothGatt g,BluetoothGattDescriptor d,int st){if(token!=generation)return;if(st==BluetoothGatt.GATT_SUCCESS)js("nativeReady('ble','BLE OBD-II')");else status("BLE notifications failed");}
        @Override public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c){if(token==generation&&c.getValue()!=null)js("nativeData("+JSONObject.quote(new String(c.getValue(),StandardCharsets.US_ASCII))+")");}
    },BluetoothDevice.TRANSPORT_LE);}catch(Exception e){status(e.toString());}}
    private void gps(){stop();try{lm=(LocationManager)getSystemService(LOCATION_SERVICE);listener=new LocationListener(){@Override public void onLocationChanged(Location l){js("nativeGps("+(l.hasSpeed()?l.getSpeed()*3.6:0)+")");}@Override public void onProviderDisabled(String p){status("GPS disabled");}@Override public void onProviderEnabled(String p){}@Override public void onStatusChanged(String p,int s,Bundle b){}};lm.requestLocationUpdates(LocationManager.GPS_PROVIDER,500,0,listener);js("setStatus('Acquiring GPS…','connecting')");}catch(Exception e){status(e.toString());}}
    private class Bridge {
        @JavascriptInterface public void connect(String type){ui.post(()->{if(type.equals("gps"))perms(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,Manifest.permission.ACCESS_COARSE_LOCATION},()->gps());else perms(btPerms(type.equals("ble")),()->choose(type.equals("ble")));});}
        @JavascriptInterface public void disconnect(){ui.post(()->stop());}
        @JavascriptInterface public void send(String value){byte[] b=value.getBytes(StandardCharsets.US_ASCII);ui.post(()->{try{if(gatt!=null&&writer!=null){int p=writer.getProperties();writer.setWriteType((p&BluetoothGattCharacteristic.PROPERTY_WRITE)!=0?BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT:BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);writer.setValue(b);if(!gatt.writeCharacteristic(writer))status("BLE write failed");}else if(socket!=null){BluetoothSocket target=socket;new Thread(()->{try{target.getOutputStream().write(b);target.getOutputStream().flush();}catch(Exception e){status(e.toString());}}).start();}else status("Adapter not connected");}catch(Exception e){status(e.toString());}});}
    }
    @Override protected void onDestroy(){stop();if(web!=null){web.removeJavascriptInterface("GoDSpeeDNative");web.destroy();web=null;}super.onDestroy();}
}
