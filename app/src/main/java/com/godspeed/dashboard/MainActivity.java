package com.godspeed.dashboard;

import android.Manifest;
import android.app.*;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.pm.PackageManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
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
    private volatile BluetoothGatt gatt;
    private BroadcastReceiver bondReceiver;
    private BroadcastReceiver discoverReceiver;
    private volatile boolean testMode;
    private volatile BluetoothGattCharacteristic testWriter;
    private final ArrayList<BluetoothGattCharacteristic> testNotifiers = new ArrayList<>();
    private int testNotifyIndex;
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
        // Gauge/menu long presses are app gestures, not Android text-selection actions.
        // The dedicated Copy adapter log button still copies diagnostics explicitly.
        web.setOnLongClickListener(v -> true);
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
    // ---- A30M test mode: pair, list Bluetooth services/characteristics, send ATI and ATZ, log raw replies ----
    private void testLog(String msg){diagnostic("A30M test: "+msg);}
    private static String bondLabel(BluetoothDevice d){int b=d.getBondState();return b==BluetoothDevice.BOND_BONDED?"paired":b==BluetoothDevice.BOND_BONDING?"pairing":"not paired";}
    private static String typeLabel(BluetoothDevice d){int t=d.getType();return t==BluetoothDevice.DEVICE_TYPE_CLASSIC?"Classic":t==BluetoothDevice.DEVICE_TYPE_LE?"LE":t==BluetoothDevice.DEVICE_TYPE_DUAL?"Dual":t==BluetoothDevice.DEVICE_TYPE_UNKNOWN?"Unknown":"type "+t;}
    private static String propNames(int p){
        ArrayList<String> n=new ArrayList<>();
        if((p&BluetoothGattCharacteristic.PROPERTY_BROADCAST)!=0)n.add("BROADCAST");
        if((p&BluetoothGattCharacteristic.PROPERTY_READ)!=0)n.add("READ");
        if((p&BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)!=0)n.add("WRITE_NO_RESPONSE");
        if((p&BluetoothGattCharacteristic.PROPERTY_WRITE)!=0)n.add("WRITE");
        if((p&BluetoothGattCharacteristic.PROPERTY_NOTIFY)!=0)n.add("NOTIFY");
        if((p&BluetoothGattCharacteristic.PROPERTY_INDICATE)!=0)n.add("INDICATE");
        if((p&BluetoothGattCharacteristic.PROPERTY_SIGNED_WRITE)!=0)n.add("SIGNED_WRITE");
        return (n.isEmpty()?"none":String.join("|",n))+" (0x"+Integer.toHexString(p)+")";
    }
    private static String escapeAscii(byte[] data,int limit){
        int n=Math.min(data.length,limit);StringBuilder sb=new StringBuilder();
        for(int i=0;i<n;i++){
            int v=data[i]&0xff;
            if(v==13)sb.append("\\r");
            else if(v==10)sb.append("\\n");
            else if(v==9)sb.append("\\t");
            else if(v>=32&&v<127)sb.append((char)v);
            else sb.append(String.format("\\x%02X",v));
        }
        if(data.length>limit)sb.append(" ...(").append(data.length-limit).append(" more bytes)");
        return sb.toString();
    }
    private static String toHex(byte[] data,int limit){
        if(data==null)return "none";
        int n=Math.min(data.length,limit);StringBuilder sb=new StringBuilder();
        for(int i=0;i<n;i++){if(i>0)sb.append(' ');sb.append(String.format("%02X",data[i]&0xff));}
        if(data.length>limit)sb.append(" ...");
        return sb.toString();
    }
    private boolean testCanWrite(BluetoothGattCharacteristic c){return c!=null&&(c.getProperties()&(BluetoothGattCharacteristic.PROPERTY_WRITE|BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE))!=0;}
    private boolean testCanNotify(BluetoothGattCharacteristic c){return c!=null&&(c.getProperties()&(BluetoothGattCharacteristic.PROPERTY_NOTIFY|BluetoothGattCharacteristic.PROPERTY_INDICATE))!=0&&c.getDescriptor(cccd)!=null;}
    private void clearDiscoverReceiver(){if(discoverReceiver!=null){try{unregisterReceiver(discoverReceiver);}catch(IllegalArgumentException ignored){}discoverReceiver=null;}}
    private void promptTestMode(){
        if(web==null)return;
        new AlertDialog.Builder(this).setTitle("A30M test connection")
            .setItems(new String[]{"Classic Bluetooth (SPP)","Bluetooth LE (GATT)"},(dlg,i)->{
                final boolean ble=i==1;
                perms(btPerms(ble),()->choose(ble,true));
            })
            .setNegativeButton("Cancel",(dlg,i)->js("nativeTestCancelled()"))
            .setOnCancelListener(dlg->js("nativeTestCancelled()"))
            .show();
    }
    private void classicScan(final BluetoothAdapter a,final ArrayList<BluetoothDevice> devices,final int token){
        clearDiscoverReceiver();
        testLog("Scanning Classic Bluetooth for 8 s...");
        js("setStatus('Scanning Classic Bluetooth...','connecting')");
        discoverReceiver=new BroadcastReceiver(){
            @Override public void onReceive(Context context,Intent intent){
                if(intent==null||intent.getAction()==null)return;
                if(BluetoothDevice.ACTION_FOUND.equals(intent.getAction())){
                    BluetoothDevice d=Build.VERSION.SDK_INT>=33?intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE,BluetoothDevice.class):intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    if(d==null)return;
                    ui.post(()->{
                        if(token!=generation||discoverReceiver==null)return;
                        String n=d.getName();
                        if(n==null||n.isEmpty())return;
                        for(BluetoothDevice x:devices)if(x.getAddress().equals(d.getAddress()))return;
                        devices.add(d);
                    });
                } else if(BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(intent.getAction())){
                    ui.post(()->finishClassicScan(devices,token));
                }
            }
        };
        try{
            IntentFilter filter=new IntentFilter();
            filter.addAction(BluetoothDevice.ACTION_FOUND);
            filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
            if(Build.VERSION.SDK_INT>=33)registerReceiver(discoverReceiver,filter,Context.RECEIVER_EXPORTED);
            else registerReceiver(discoverReceiver,filter);
            if(!a.startDiscovery()){finishClassicScan(devices,token);return;}
            ui.postDelayed(()->finishClassicScan(devices,token),9000);
        }catch(Exception e){testLog("Classic scan error: "+e);finishClassicScan(devices,token);}
    }
    private void finishClassicScan(ArrayList<BluetoothDevice> devices,int token){
        if(token!=generation||discoverReceiver==null)return;
        clearDiscoverReceiver();
        BluetoothAdapter a=adapter();
        if(a!=null&&a.isDiscovering())try{a.cancelDiscovery();}catch(Exception ignored){}
        Collections.sort(devices,(x,y)->Integer.compare(isA30M(x)?0:x.getBondState()==BluetoothDevice.BOND_BONDED?1:2,isA30M(y)?0:y.getBondState()==BluetoothDevice.BOND_BONDED?1:2));
        testLog("Classic scan done; "+devices.size()+" devices in list");
        showDevices(devices,false,token);
    }
    private void runClassicTest(BluetoothSocket s,BluetoothDevice d,int token){
        try{
            InputStream in=s.getInputStream();OutputStream out=s.getOutputStream();
            testLog("Classic Bluetooth (SPP) connected to "+deviceName(d)+" "+d.getAddress());
            testLog("Device type "+typeLabel(d)+", bond "+bondLabel(d));
            BluetoothClass bc=d.getBluetoothClass();
            if(bc!=null)testLog("Bluetooth device class "+Integer.toHexString(bc.getDeviceClass()));
            testClassicExchange(in,out,"ATI",token);
            if(token!=generation)return;
            testClassicExchange(in,out,"ATZ",token);
            if(token!=generation)return;
            testLog("Classic test complete. Tap Copy adapter log.");
            js("setStatus('A30M test done - Copy adapter log','')");
        }catch(Exception e){if(token==generation)testLog("Classic test error: "+e);}
    }
    private void testClassicExchange(InputStream in,OutputStream out,String cmd,int token){
        try{
            byte[] junk=new byte[256];
            while(in.available()>0)in.read(junk);
            if(token!=generation)return;
            testLog("TX "+cmd+"\\r");
            out.write((cmd+"\r").getBytes(StandardCharsets.US_ASCII));out.flush();
            long start=System.currentTimeMillis(),last=0;boolean prompt=false;
            ByteArrayOutputStream buf=new ByteArrayOutputStream();
            while(System.currentTimeMillis()-start<6000&&token==generation){
                int avail=in.available();
                if(avail>0){
                    byte[] tmp=new byte[Math.min(avail,1024)];
                    int n=in.read(tmp);
                    if(n<=0)break;
                    buf.write(tmp,0,n);last=System.currentTimeMillis();
                    for(int i=0;i<n;i++)if(tmp[i]=='>'){prompt=true;break;}
                    if(prompt)break;
                }else{
                    if(buf.size()>0&&last>0&&System.currentTimeMillis()-last>=800)break;
                    try{Thread.sleep(50);}catch(InterruptedException e){break;}
                }
            }
            byte[] reply=buf.toByteArray();
            if(reply.length==0)testLog(cmd+" reply: no data within 6 s");
            else{
                testLog(cmd+" reply text: "+escapeAscii(reply,500));
                testLog(cmd+" reply hex: "+toHex(reply,500));
            }
        }catch(Exception e){if(token==generation)testLog(cmd+" failed: "+e);}
    }
    private void runBleTestDiscovery(BluetoothGatt g,int token){
        if(token!=generation)return;
        testLog("GATT services: "+g.getServices().size());
        for(BluetoothGattService svc:g.getServices()){
            testLog("Service "+svc.getUuid());
            for(BluetoothGattCharacteristic c:svc.getCharacteristics()){
                testLog("  Characteristic "+c.getUuid()+" props="+propNames(c.getProperties()));
                for(BluetoothGattDescriptor ds:c.getDescriptors())testLog("    Descriptor "+ds.getUuid());
            }
        }
        testNotifiers.clear();
        BluetoothGattCharacteristic uartWriter=null,fallbackWriter=null;
        for(BluetoothGattService svc:g.getServices()){
            for(BluetoothGattCharacteristic c:svc.getCharacteristics()){
                if(testCanWrite(c)){
                    if(UART_SERVICES.contains(svc.getUuid())){if(uartWriter==null)uartWriter=c;}
                    else if(fallbackWriter==null)fallbackWriter=c;
                }
                if(testCanNotify(c)&&!testNotifiers.contains(c))testNotifiers.add(c);
            }
        }
        testWriter=uartWriter!=null?uartWriter:fallbackWriter;
        testNotifyIndex=0;
        testLog("Write characteristic: "+(testWriter==null?"none":testWriter.getUuid().toString()));
        testLog("Notify/indicate characteristics: "+testNotifiers.size());
        if(testNotifiers.isEmpty()){scheduleBleTest(token);return;}
        enableNotifier(g,0,token);
    }
    private void enableNotifier(BluetoothGatt g,int idx,int token){
        if(token!=generation)return;
        if(idx>=testNotifiers.size()){scheduleBleTest(token);return;}
        BluetoothGattCharacteristic c=testNotifiers.get(idx);
        boolean armed=g.setCharacteristicNotification(c,true);
        BluetoothGattDescriptor desc=c.getDescriptor(cccd);
        byte[] value=(c.getProperties()&BluetoothGattCharacteristic.PROPERTY_NOTIFY)!=0?BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE:BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
        boolean accepted=false;
        if(armed&&desc!=null){
            if(Build.VERSION.SDK_INT>=33)accepted=g.writeDescriptor(desc,value)==BluetoothStatusCodes.SUCCESS;
            else{desc.setValue(value);accepted=g.writeDescriptor(desc);}
        }
        if(!accepted){
            testLog("Could not enable notifications on "+c.getUuid());
            testNotifyIndex=idx+1;
            enableNotifier(g,testNotifyIndex,token);
        }
    }
    private void scheduleBleTest(int token){
        if(token!=generation)return;
        if(testWriter==null){
            testLog("No writable GATT characteristic; cannot send ATI/ATZ.");
            testLog("BLE test complete. Tap Copy adapter log.");
            js("setStatus('A30M test done - Copy adapter log','')");
            return;
        }
        testLog("Will send ATI and ATZ on "+testWriter.getUuid());
        ui.postDelayed(()->bleSendTest("ATI",token),500);
        ui.postDelayed(()->bleSendTest("ATZ",token),3500);
        ui.postDelayed(()->{if(token==generation){testLog("BLE test complete. Tap Copy adapter log.");js("setStatus('A30M test done - Copy adapter log','')");}},6500);
    }
    private void bleSendTest(String cmd,int token){
        if(token!=generation||gatt==null||testWriter==null)return;
        BluetoothGatt g=gatt;BluetoothGattCharacteristic w=testWriter;
        byte[] b=(cmd+"\r").getBytes(StandardCharsets.US_ASCII);
        testLog("TX "+cmd+"\\r");
        int p=w.getProperties();
        int type=(p&BluetoothGattCharacteristic.PROPERTY_WRITE)!=0?BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT:BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
        boolean accepted;
        if(Build.VERSION.SDK_INT>=33)accepted=g.writeCharacteristic(w,b,type)==BluetoothStatusCodes.SUCCESS;
        else{w.setWriteType(type);w.setValue(b);accepted=g.writeCharacteristic(w);}
        if(!accepted)testLog("Could not queue "+cmd+" write (GATT busy or rejected)");
    }
    private void stopScan(){if(scanner!=null&&scan!=null)try{scanner.stopScan(scan);}catch(Exception ignored){}scan=null;scanner=null;}
    private void stop(){generation++;testMode=false;clearBondReceiver();clearDiscoverReceiver();stopScan();if(lm!=null&&listener!=null)lm.removeUpdates(listener);listener=null;if(gatt!=null){try{gatt.disconnect();gatt.close();}catch(Exception ignored){}gatt=null;}writer=null;testWriter=null;testNotifiers.clear();testNotifyIndex=0;bleReady=false;if(socket!=null){try{socket.close();}catch(Exception ignored){}socket=null;}}
    private void choose(boolean ble, boolean test){
        stop(); testMode=test; final int token=generation;
        try{BluetoothAdapter a=adapter();if(a==null||!a.isEnabled()){status("Enable Bluetooth in Android settings");return;}
        ArrayList<BluetoothDevice> devices=new ArrayList<>(a.getBondedDevices());
        HashSet<String> advertised=new HashSet<>();
        if(!ble){if(testMode){classicScan(a,devices,token);return;}Collections.sort(devices,(x,y)->Integer.compare(isA30M(x)?0:1,isA30M(y)?0:1));showDevices(devices,false,token);return;}
        scanner=a.getBluetoothLeScanner();if(scanner==null){status("BLE scanning unavailable");return;}
        scan=new ScanCallback(){@Override public void onScanResult(int t,ScanResult r){ui.post(()->{if(token==generation&&scan!=null){BluetoothDevice d=r.getDevice();boolean first=advertised.add(d.getAddress());if(!devices.contains(d))devices.add(d);if(testMode&&first&&isA30M(d)){ScanRecord rec=r.getScanRecord();testLog("BLE advert "+deviceName(d)+" "+d.getAddress()+" RSSI="+r.getRssi()+" raw="+(rec==null?"none":toHex(rec.getBytes(),120)));}}});}@Override public void onScanFailed(int e){if(token==generation){stopScan();status("BLE scan failed: "+e);}}};
        scanner.startScan(null,new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),scan);js("setStatus('Scanning BLE…','connecting')");
        ui.postDelayed(()->{if(token==generation&&scan!=null){stopScan();for(Iterator<BluetoothDevice> it=devices.iterator();it.hasNext();){BluetoothDevice d=it.next();if(!advertised.contains(d.getAddress())&&!isA30M(d)&&d.getType()!=BluetoothDevice.DEVICE_TYPE_LE&&d.getType()!=BluetoothDevice.DEVICE_TYPE_DUAL)it.remove();}Collections.sort(devices,(x,y)->Integer.compare(isA30M(x)?0:advertised.contains(x.getAddress())?1:2,isA30M(y)?0:advertised.contains(y.getAddress())?1:2));diagnostic("BLE scan: "+advertised.size()+" advertising devices; "+devices.size()+" candidates");showDevices(devices,true,token);}},4500);
        }catch(Exception e){status(e.toString());}
    }
    private void showDevices(ArrayList<BluetoothDevice> devices, boolean ble, int token) {
        if(devices.isEmpty()){status("No devices found; check adapter power and pairing");return;}
        String[] names=new String[devices.size()];
        for(int i=0;i<devices.size();i++) {
            BluetoothDevice d=devices.get(i);
            names[i]=deviceName(d)+(d.getBondState()==BluetoothDevice.BOND_BONDED?" · Paired":" · Not paired")+"\n"+d.getAddress();
        }
        new AlertDialog.Builder(this).setTitle(ble?"Choose BLE OBD-II":"Choose paired OBD-II")
            .setItems(names,(dlg,i)->{if(token==generation)confirmDevice(devices.get(i),ble,token);})
            .setOnCancelListener(dlg->{if(token==generation)status("Connection cancelled");}).show();
    }
    private void confirmDevice(BluetoothDevice d,boolean ble,int token) {
        if(token!=generation)return;
        final boolean paired=d.getBondState()==BluetoothDevice.BOND_BONDED;
        AlertDialog.Builder confirm=new AlertDialog.Builder(this)
            .setTitle(deviceName(d))
            .setMessage(paired?"Already paired with Android. Connect GoDSpeeD to this adapter?":
                "Accept the Android Bluetooth pairing request when it appears. GoDSpeeD will then connect automatically.")
            .setPositiveButton(paired?"Connect":"Pair & connect",(dialog,which)->{
                if(token==generation)pairThenConnect(d,ble,token);
            })
            .setNegativeButton("Cancel",(dialog,which)->{if(token==generation)status("Connection cancelled");})
            .setOnCancelListener(dialog->{if(token==generation)status("Connection cancelled");});
        // Some BLE UART adapters use an unbonded GATT link rather than Android bonding.
        if(ble&&!paired)confirm.setNeutralButton("Connect without pairing",(dialog,which)->{
            if(token==generation)openSelectedDevice(d,true,token);
        });
        confirm.show();
    }
    private void clearBondReceiver() {
        if(bondReceiver!=null){try{unregisterReceiver(bondReceiver);}catch(IllegalArgumentException ignored){}bondReceiver=null;}
    }
    private void openSelectedDevice(BluetoothDevice d,boolean ble,int token) {
        if(token!=generation)return;
        clearBondReceiver();
        diagnostic(deviceName(d)+" selected via "+(ble?"Bluetooth LE":"Classic Bluetooth")+
            (d.getBondState()==BluetoothDevice.BOND_BONDED?" (Android paired)":" (unpaired GATT)"));
        js("setStatus('Connecting adapter…','connecting')");
        if(ble)connectBle(d,token,0);else connectClassic(d,token);
    }
    private void pairThenConnect(BluetoothDevice d,boolean ble,int token) {
        if(token!=generation)return;
        if(d.getBondState()==BluetoothDevice.BOND_BONDED){openSelectedDevice(d,ble,token);return;}
        clearBondReceiver();
        js("setStatus('Accept Android pairing…','connecting')");
        diagnostic("Waiting for Android pairing confirmation for "+deviceName(d));
        bondReceiver=new BroadcastReceiver() {
            @Override public void onReceive(Context context,Intent intent) {
                if(token!=generation||!BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(intent.getAction()))return;
                BluetoothDevice changed=Build.VERSION.SDK_INT>=33?
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE,BluetoothDevice.class):
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if(changed==null||!d.equals(changed))return;
                int result=d.getBondState();
                if(result==BluetoothDevice.BOND_BONDED){
                    clearBondReceiver();
                    diagnostic("Android pairing accepted.");
                    ui.postDelayed(()->openSelectedDevice(d,ble,token),500);
                }else if(result==BluetoothDevice.BOND_NONE &&
                    intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE,BluetoothDevice.BOND_NONE)==BluetoothDevice.BOND_BONDING){
                    clearBondReceiver();status("Pairing cancelled or rejected");
                }
            }
        };
        try{
            IntentFilter filter=new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
            if(Build.VERSION.SDK_INT>=33)registerReceiver(bondReceiver,filter,Context.RECEIVER_EXPORTED);
            else registerReceiver(bondReceiver,filter);
            if(d.getBondState()==BluetoothDevice.BOND_BONDED){openSelectedDevice(d,ble,token);return;}
            if(d.getBondState()!=BluetoothDevice.BOND_BONDING&&!d.createBond()){
                clearBondReceiver();status("Could not start Android pairing");return;
            }
            ui.postDelayed(()->{
                if(token==generation&&bondReceiver!=null){
                    if(d.getBondState()==BluetoothDevice.BOND_BONDED)openSelectedDevice(d,ble,token);
                    else{clearBondReceiver();status("Pairing timed out; accept Android's pairing request first");}
                }
            },45000);
        }catch(Exception e){clearBondReceiver();status("Pairing failed: "+e.getMessage());}
    }
    private void connectClassic(BluetoothDevice d,int token){new Thread(()->{BluetoothSocket local=null;try{local=d.createRfcommSocketToServiceRecord(spp);final BluetoothSocket connection=local;ui.post(()->{if(token==generation)socket=connection;else try{connection.close();}catch(Exception ignored){}});local.connect();if(token!=generation){local.close();return;}if(testMode){runClassicTest(local,d,token);return;}diagnostic("Classic Bluetooth serial socket opened; checking protocol.");js("nativeReady('paired',"+JSONObject.quote(d.getName()==null?"OBD-II":d.getName())+")");InputStream in=local.getInputStream();byte[] buf=new byte[1024];int n;while((n=in.read(buf))!=-1&&token==generation)js("nativeData("+JSONObject.quote(new String(buf,0,n,StandardCharsets.US_ASCII))+")");if(token==generation)status("Bluetooth disconnected");}catch(Exception e){if(token==generation)status(e.toString());}finally{if(local!=null)try{local.close();}catch(Exception ignored){}}}).start();}
    private void connectBle(BluetoothDevice d,int token,int attempt) {
        try {
            final boolean a30m=isA30M(d);
            final String name=deviceName(d);
            final BluetoothGattCallback callback=new BluetoothGattCallback() {
                private BluetoothGattCharacteristic notifier;
                private boolean ready;
                private int diagnosticPackets;
                @Override public void onConnectionStateChange(BluetoothGatt g,int st,int ns) {
                    if(token!=generation||gatt!=g)return;
                    if(st==BluetoothGatt.GATT_SUCCESS&&ns==BluetoothProfile.STATE_CONNECTED) {
                        if(testMode)testLog("BLE connected to "+name+" "+d.getAddress()+" type "+typeLabel(d)+" bond "+bondLabel(d)+"; discovering services");
                        else diagnostic(name+" BLE connected; discovering GATT services");
                        if(!g.discoverServices())status("BLE service discovery could not start");
                    } else if(st==133&&!ready&&attempt==0){
                        ui.post(()->{
                            if(token!=generation||gatt!=g)return;
                            diagnostic("BLE error 133; closing failed connection and retrying once.");
                            try{g.close();}catch(Exception ignored){}
                            gatt=null;writer=null;bleReady=false;
                            ui.postDelayed(()->{if(token==generation)connectBle(d,token,1);},1000);
                        });
                    } else status("BLE disconnected: "+st);
                }
                private boolean canWrite(BluetoothGattCharacteristic c) {
                    return c!=null&&(c.getProperties()&(BluetoothGattCharacteristic.PROPERTY_WRITE|BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE))!=0;
                }
                private boolean canNotify(BluetoothGattCharacteristic c) {
                    return c!=null&&(c.getProperties()&(BluetoothGattCharacteristic.PROPERTY_NOTIFY|BluetoothGattCharacteristic.PROPERTY_INDICATE))!=0&&c.getDescriptor(cccd)!=null;
                }
                @Override public void onServicesDiscovered(BluetoothGatt g,int st) {
                    if(token!=generation||gatt!=g)return;
                    if(st!=BluetoothGatt.GATT_SUCCESS){status("BLE services unavailable: "+st);return;}
                    if(testMode){runBleTestDiscovery(g,token);return;}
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
                    if(token!=generation||gatt!=g)return;
                    if(testMode){
                        if(!cccd.equals(d.getUuid()))return;
                        testLog("Notifications on "+d.getCharacteristic().getUuid()+" -> "+(st==BluetoothGatt.GATT_SUCCESS?"enabled":"failed ("+st+")"));
                        testNotifyIndex++;
                        enableNotifier(g,testNotifyIndex,token);
                        return;
                    }
                    if(notifier==null||!cccd.equals(d.getUuid())||!notifier.equals(d.getCharacteristic())||ready)return;
                    if(st==BluetoothGatt.GATT_SUCCESS){
                        ready=true;bleReady=true;diagnostic("BLE notifications enabled; checking serial protocol");js("nativeReady('ble',"+JSONObject.quote(name)+")");
                    } else status("BLE notifications failed: "+st);
                }
                @Override public void onCharacteristicWrite(BluetoothGatt g,BluetoothGattCharacteristic c,int st) {
                    if(token==generation&&gatt==g){
                        if(testMode){testLog("Write to "+c.getUuid()+" -> "+(st==BluetoothGatt.GATT_SUCCESS?"accepted":"failed ("+st+")"));return;}
                        if(st!=BluetoothGatt.GATT_SUCCESS)status("BLE write error: "+st);else if(a30m&&diagnosticPackets==0)diagnostic("A30M BLE accepted characteristic write (not proof of OBD response)");}
                }
                private void receive(BluetoothGattCharacteristic c, byte[] data) {
                    if(token!=generation||data==null)return;
                    if(testMode){
                        testLog("RX "+c.getUuid()+" ("+data.length+" bytes) text: "+escapeAscii(data,400));
                        testLog("RX hex: "+toHex(data,400));
                        return;
                    }
                    if(ready&&notifier!=null&&notifier.equals(c)){
                        if(a30m&&diagnosticPackets++<4)diagnostic("A30M received "+data.length+" BLE bytes");
                        js("nativeData("+JSONObject.quote(new String(data,StandardCharsets.US_ASCII))+")");
                    }
                }
                @Override public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c) {
                    if(gatt==g)receive(c,c.getValue());
                }
                @Override public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c,byte[] data) {
                    if(gatt==g)receive(c,data);
                }
            };
            gatt=d.connectGatt(this,false,callback,BluetoothDevice.TRANSPORT_LE);
            if(gatt==null){status("Unable to open BLE connection");return;}
            final BluetoothGatt connection=gatt;
            ui.postDelayed(()->{if(token==generation&&gatt==connection&&!bleReady&&!testMode)status("BLE connection/notification setup timed out");},18000);
        }catch(Exception e){status(e.toString());}
    }
    private void gps(){stop();try{lm=(LocationManager)getSystemService(LOCATION_SERVICE);listener=new LocationListener(){@Override public void onLocationChanged(Location l){js("nativeGps("+(l.hasSpeed()?l.getSpeed()*3.6:0)+")");}@Override public void onProviderDisabled(String p){status("GPS disabled");}@Override public void onProviderEnabled(String p){}@Override public void onStatusChanged(String p,int s,Bundle b){}};lm.requestLocationUpdates(LocationManager.GPS_PROVIDER,500,0,listener);js("setStatus('Acquiring GPS…','connecting')");}catch(Exception e){status(e.toString());}}
    private class Bridge {
        @JavascriptInterface public void connect(String type){ui.post(()->{if(type.equals("gps"))perms(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,Manifest.permission.ACCESS_COARSE_LOCATION},()->gps());else perms(btPerms(type.equals("ble")),()->choose(type.equals("ble"),false));});}
        @JavascriptInterface public void testA30M(){ui.post(()->promptTestMode());}
        @JavascriptInterface public void copyDiagnostics(String report){ui.post(()->{
            ClipboardManager clipboard=(ClipboardManager)getSystemService(CLIPBOARD_SERVICE);
            if(clipboard!=null){clipboard.setPrimaryClip(ClipData.newPlainText("GoDSpeeD adapter log",report));Toast.makeText(MainActivity.this,"Adapter log copied",Toast.LENGTH_SHORT).show();}
        });}
        @JavascriptInterface public void disconnect(){ui.post(()->stop());}
        @JavascriptInterface public void send(String value){byte[] b=value.getBytes(StandardCharsets.US_ASCII);ui.post(()->{try{if(gatt!=null&&writer!=null){int p=writer.getProperties();int type=(p&BluetoothGattCharacteristic.PROPERTY_WRITE)!=0?BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT:BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;boolean accepted;if(Build.VERSION.SDK_INT>=33)accepted=gatt.writeCharacteristic(writer,b,type)==BluetoothStatusCodes.SUCCESS;else{writer.setWriteType(type);writer.setValue(b);accepted=gatt.writeCharacteristic(writer);}if(!accepted)status("BLE write failed");}else if(socket!=null){BluetoothSocket target=socket;new Thread(()->{try{target.getOutputStream().write(b);target.getOutputStream().flush();}catch(Exception e){status(e.toString());}}).start();}else status("Adapter not connected");}catch(Exception e){status(e.toString());}});}
    }
    @Override protected void onDestroy(){stop();if(web!=null){web.removeJavascriptInterface("GoDSpeeDNative");web.destroy();web=null;}super.onDestroy();}
}

