package org.telesip.probe;

import android.net.Uri;
import android.telecom.*;
import java.util.*;

public class Calls extends ConnectionService {
    private static final Set<Sim> live = new HashSet<>();
    static void endAll(){
        for(Sim s:new ArrayList<>(live)) s.finish(DisconnectCause.LOCAL,"stop");
    }
    static Uri number(String id){
        return Uri.parse("tel:+1202555010"+("A".equals(id)?"1":"2"));
    }
    private String line(ConnectionRequest request){
        for(String id:Main.IDS) if(Main.handle(this,id).equals(request.getAccountHandle()))return id;
        return "?";
    }
    @Override public Connection onCreateIncomingConnection(PhoneAccountHandle h,ConnectionRequest r){
        return create(r,true);
    }
    @Override public Connection onCreateOutgoingConnection(PhoneAccountHandle h,ConnectionRequest r){
        return create(r,false);
    }
    @Override public void onCreateIncomingConnectionFailed(PhoneAccountHandle h,ConnectionRequest r){
        Main.log(this,line(r)+" incoming FAILED");
    }
    @Override public void onCreateOutgoingConnectionFailed(PhoneAccountHandle h,ConnectionRequest r){
        Main.log(this,line(r)+" outgoing FAILED");
    }
    private Connection create(ConnectionRequest r,boolean in){
        String id=line(r);
        Uri addr=in?number(id):r.getAddress();
        if(id.equals("?") || addr==null || (!in && !("tel".equals(addr.getScheme()) ||
            "sip".equals(addr.getScheme())))){
            Main.log(this,"拒绝未知账户或地址");
            return Connection.createFailedConnection(new DisconnectCause(DisconnectCause.ERROR));
        }
        return new Sim(id,in,addr);
    }
    final class Sim extends Connection {
        final String tag;
        boolean ended;
        final Runnable connect=()->{if(getState()==STATE_DIALING)activate("simulated answer");};
        final Runnable timeout=()->{
            if(getState()==STATE_RINGING)finish(DisconnectCause.MISSED,"missed");
            else finish(DisconnectCause.REMOTE,"timeout");
        };
        Sim(String id,boolean in,Uri uri){
            tag=id+" #"+UUID.randomUUID().toString().substring(0,8)+" ";
            live.add(this);
            setAddress(uri,TelecomManager.PRESENTATION_ALLOWED);
            setAudioModeIsVoip(true);
            setConnectionCapabilities(CAPABILITY_SUPPORT_HOLD|CAPABILITY_HOLD|CAPABILITY_MUTE);
            setInitializing();
            if(in)setRinging();
            else {setDialing();Main.ui.postDelayed(connect,2000);}
            event((in?"IN ringing ":"OUT dialing ")+uri.getScheme());
            Main.ui.postDelayed(timeout,in?35000:120000);
        }
        void event(String msg){Main.log(Calls.this,tag+msg);}
        void activate(String why){
            if(ended)return;
            Main.ui.removeCallbacks(timeout);
            Main.ui.postDelayed(timeout,120000);
            setActive();
            event(why+" ACTIVE");
        }
        void finish(int cause,String why){
            if(ended)return;
            ended=true;
            Main.ui.removeCallbacks(connect);
            Main.ui.removeCallbacks(timeout);
            live.remove(this);
            setDisconnected(new DisconnectCause(cause));
            destroy();
            event("END "+why);
        }
        public void onAnswer(){if(getState()==STATE_RINGING)activate("answer");}
        public void onAnswer(int video){onAnswer();}
        public void onReject(){finish(DisconnectCause.REJECTED,"reject");}
        public void onReject(int reason){onReject();}
        public void onReject(String message){onReject();}
        public void onAbort(){finish(DisconnectCause.CANCELED,"abort");}
        public void onDisconnect(){finish(DisconnectCause.LOCAL,"disconnect");}
        public void onHold(){
            if(!ended && getState()==STATE_ACTIVE){setOnHold();event("HOLD");}
        }
        public void onUnhold(){if(getState()==STATE_HOLDING)activate("unhold");}
        public void onSilence(){event("silence");}
        public void onPlayDtmfTone(char c){event("DTMF start");}
        public void onStopDtmfTone(){event("DTMF stop");}
        public void onMuteStateChanged(boolean muted){event("mute="+muted);}
        public void onCallEndpointChanged(CallEndpoint e){event("endpoint="+e.getEndpointType());}
        public void onAvailableCallEndpointsChanged(List<CallEndpoint> endpoints){
            List<Integer> types=new ArrayList<>();
            for(CallEndpoint e:endpoints)types.add(e.getEndpointType());
            event("available="+types);
        }
        public void onCallAudioStateChanged(CallAudioState a){
            event("legacy route="+a.getRoute()+" mute="+a.isMuted());
        }
    }
}
