package io.github.spinor001.xiugou;

import org.json.*;

/** Per-media settings. Do not store paths, URLs, tokens or external subtitle grants. */
final class PlaybackState {
    static final String FILE="player-records";
    static final int UNSET=Integer.MIN_VALUE;
    long position,length,updated;
    int audio=UNSET,subtitle=UNSET;
    int audioMs,subtitleMs,secondMs;

    static PlaybackState read(String raw){
        PlaybackState s=new PlaybackState();
        if(raw==null)return s;
        try{
            JSONArray row=new JSONArray(raw);
            s.updated=row.optLong(0);
            s.position=Math.max(0,row.optLong(1));
            s.length=Math.max(0,row.optLong(2));
            s.audio=row.optInt(3,UNSET);
            s.subtitle=row.optInt(4,UNSET);
            s.audioMs=delay(row.optInt(5));s.subtitleMs=delay(row.optInt(6));s.secondMs=delay(row.optInt(7));
        }catch(JSONException ignored){}
        return s;
    }
    private static int delay(int n){return Math.max(-5000,Math.min(5000,n));}
    String encode(){
        updated=System.currentTimeMillis();
        return new JSONArray().put(updated).put(position).put(length).put(audio).put(subtitle)
                .put(audioMs).put(subtitleMs).put(secondMs).toString();
    }
    long resume(long duration){
        if(duration<=0||position<1000||duration-position<=Math.min(2000,duration/10))return 0;
        // A document provider may recycle an existing URI for different media.
        if(length>0&&Math.abs(duration-length)>Math.max(1500,duration/50))return 0;
        return position;
    }
}
