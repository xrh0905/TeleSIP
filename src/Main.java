package org.telesip.probe;

import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.net.Uri;
import android.os.*;
import android.telecom.*;
import android.view.*;
import android.widget.*;
import java.text.SimpleDateFormat;
import java.util.*;

public class Main extends Activity {
    static final String[] IDS = {"A","B"};
    static final Handler ui = new Handler(Looper.getMainLooper());
    static Runnable changed;
    TelecomManager tm;
    TextView status, events;
    LinearLayout panel;
    Runnable pending;

    static PhoneAccountHandle handle(Context c,String id) {
        return new PhoneAccountHandle(new ComponentName(c, Calls.class), id);
    }
    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("probe", MODE_PRIVATE);
    }
    static String history(Context c) {return prefs(c).getString("events","");}
    static void log(Context c,String event) {
        String line = new SimpleDateFormat("MM-dd HH:mm:ss.SSS",Locale.US).format(new Date())+" "+event;
        android.util.Log.i("TelecomProbe",line);
        String all = line+"\n"+history(c);
        prefs(c).edit().putString("events",all.substring(0,Math.min(16000,all.length()))).apply();
        if(changed!=null) changed.run();
    }
    int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    TextView label(String text,int size){
        TextView v=new TextView(this);
        v.setText(text);
        v.setTextSize(size);
        v.setTextColor(0xff163448);
        v.setPadding(dp(5),dp(6),dp(5),dp(6));
        panel.addView(v);
        return v;
    }
    LinearLayout row(){
        LinearLayout r=new LinearLayout(this);
        panel.addView(r);
        return r;
    }
    void button(LinearLayout r,String title,Runnable action){
        Button b=new Button(this);
        b.setAllCaps(false);
        b.setText(title);
        b.setTextSize(14);
        b.setTextColor(Color.WHITE);
        b.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xff006b65));
        b.setOnClickListener(v->{
            try{action.run();}catch(RuntimeException e){log(this,title+" "+e);}
            refresh();
        });
        r.addView(b,new LinearLayout.LayoutParams(0,-2,1));
    }
    public void onCreate(Bundle state){
        super.onCreate(state);
        tm=getSystemService(TelecomManager.class);
        ScrollView scroll=new ScrollView(this);
        scroll.setBackgroundColor(0xfff2f7f9);
        scroll.setOnApplyWindowInsetsListener((v,i)->{
            Insets s=i.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
            v.setPadding(s.left,s.top,s.right,s.bottom);
            return i;
        });
        panel=new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(12),dp(8),dp(12),dp(16));
        scroll.addView(panel);
        setContentView(scroll);
        label("TelecomProbe   /   双线路测试",23).setTypeface(Typeface.DEFAULT_BOLD);
        label("本地模拟，无语音。可能响铃、占用系统通话及写入记录。请勿设为默认线路，测完移除。",14);
        status=label("",14);
        LinearLayout setup=row();
        button(setup,"注册 A + B",()->accounts(true));
        button(setup,"启用线路 ↗",this::settings);
        button(setup,"刷新",()->{
            if(checkSelfPermission(android.Manifest.permission.READ_PHONE_NUMBERS)!=PackageManager.PERMISSION_GRANTED)
                requestPermissions(new String[]{android.Manifest.permission.READ_PHONE_NUMBERS},2);
            else log(this,report());
        });
        for(String id:IDS){
            LinearLayout r=row();
            button(r,id+" 来电",()->incoming(id));
            button(r,id+" 10秒后来电",()->delay(id));
            button(r,id+" 呼出 SIP",()->outgoing(id));
        }
        LinearLayout clear=row();
        button(clear,"取消定时 / 结束模拟",this::stop);
        button(clear,"移除线路",()->{stop();accounts(false);});
        LinearLayout logs=row();
        button(logs,"复制报告",()->{
            getSystemService(ClipboardManager.class).setPrimaryClip(
                ClipData.newPlainText("TelecomProbe",report()+"\n"+history(this)));
            Toast.makeText(this,"报告已复制",Toast.LENGTH_SHORT).show();
        });
        button(logs,"清空事件",()->prefs(this).edit().clear().apply());
        label("事件 · 最新在前",17);
        events=label("",13);
        events.setTextIsSelectable(true);
    }
    public void onRequestPermissionsResult(int code,String[] names,int[] results){
        super.onRequestPermissionsResult(code,names,results);
        log(this,report());
        refresh();
    }
    public void onResume(){
        super.onResume();
        changed=()->events.setText(history(this));
        refresh();
    }
    public void onPause(){changed=null;super.onPause();}
    public void onDestroy(){cancel();super.onDestroy();}
    void refresh(){status.setText(report());events.setText(history(this));}
    String report(){
        String s=Build.MANUFACTURER+" "+Build.MODEL+" · Android "+Build.VERSION.RELEASE+
            " / API "+Build.VERSION.SDK_INT+"\nTelecom feature = "+
            getPackageManager().hasSystemFeature(PackageManager.FEATURE_TELECOM);
        try{
            String pkg=tm.getDefaultDialerPackage();
            s+="\n电话应用 "+pkg;
            if(pkg!=null)s+=" "+getPackageManager().getPackageInfo(pkg,0).versionName;
        }catch(Exception e){s+=" "+e.getClass().getSimpleName();}
        for(String id:IDS){
            s+="\n"+id+"  ";
            try{
                PhoneAccountHandle h=handle(this,id);
                PhoneAccount p=tm.getPhoneAccount(h);
                if(p==null){s+="未注册或不可见";continue;}
                s+=p.isEnabled()?"已启用":"等待手动启用";
                s+=" · "+p.getSupportedUriSchemes();
                if(p.isEnabled()){
                    s+=" 入="+permitted(h,true)+" 出="+permitted(h,false);
                }
            }catch(SecurityException e){s+=" 查询受限 · 刷新可申请权限";}
            catch(RuntimeException e){s+=" "+e.getClass().getSimpleName();}
        }
        return s;
    }
    String permitted(PhoneAccountHandle h,boolean incoming){
        try{
            return String.valueOf(incoming?tm.isIncomingCallPermitted(h):tm.isOutgoingCallPermitted(h));
        }catch(SecurityException e){return "受限";}
        catch(RuntimeException e){return e.getClass().getSimpleName();}
    }
    void accounts(boolean add){
        for(String id:IDS)try{
            PhoneAccountHandle h=handle(this,id);
            if(add){
                tm.registerPhoneAccount(PhoneAccount.builder(h,"Probe "+id)
                    .setCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER)
                    .setSupportedUriSchemes(Arrays.asList("tel","sip"))
                    .setHighlightColor(id.equals("A")?0xff00766f:0xff7540aa).build());
            }else tm.unregisterPhoneAccount(h);
            log(this,id+(add?" 注册请求完成":" 移除请求完成"));
        }catch(RuntimeException e){log(this,id+" "+e);}
        log(this,report());
    }
    void settings(){
        for(String action:new String[]{TelecomManager.ACTION_CHANGE_PHONE_ACCOUNTS,
            TelecomManager.ACTION_SHOW_CALL_SETTINGS,android.provider.Settings.ACTION_SETTINGS}){
            try{startActivity(new Intent(action));log(this,action);return;}
            catch(RuntimeException e){log(this,action+" "+e);}
        }
    }
    boolean ready(String id){
        PhoneAccount p;
        try{p=tm.getPhoneAccount(handle(this,id));}
        catch(SecurityException e){log(this,"账户查询受限，尝试实际请求");return true;}
        if(p!=null && p.isEnabled())return true;
        log(this,id+" 请先注册并在电话设置中启用");
        return false;
    }
    void incoming(String id){
        try{
            if(!ready(id))return;
            Bundle b=new Bundle();
            b.putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS,Calls.number(id));
            log(this,id+" 请求来电 locked="+getSystemService(KeyguardManager.class).isKeyguardLocked());
            tm.addNewIncomingCall(handle(this,id),b);
        }catch(RuntimeException e){log(this,id+" 来电 "+e);}
    }
    void delay(String id){
        if(!ready(id))return;
        cancel();
        pending=()->{pending=null;incoming(id);};
        ui.postDelayed(pending,10000);
        log(this,id+" 已定时，可立即锁屏");
    }
    void cancel(){
        if(pending!=null){ui.removeCallbacks(pending);pending=null;log(this,"定时取消");}
    }
    void stop(){cancel();Calls.endAll();log(this,"结束所有模拟通话");}
    void outgoing(String id){
        if(!ready(id))return;
        if(checkSelfPermission(android.Manifest.permission.CALL_PHONE)!=PackageManager.PERMISSION_GRANTED){
            requestPermissions(new String[]{android.Manifest.permission.CALL_PHONE},1);
            log(this,"如同意电话权限，请再点一次呼出");
            return;
        }
        Bundle b=new Bundle();
        b.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE,handle(this,id));
        log(this,id+" 请求 SIP 呼出");
        tm.placeCall(Uri.parse("sip:test"+id+"@probe.invalid"),b);
    }
}
