package io.github.spinor001.xiugou;

import android.content.*;
import android.net.Uri;
import java.io.File;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import org.json.*;

/** Incomplete tasks only. A process death leaves a paused entry, never an implicit BT restart. */
final class SavedTask {
    static final int HISTORY_LIMIT=300;
    final String id,name;
    String source,tree,customName,sha256;
    volatile long limitBps,budget,used;
    volatile int priority;
    volatile boolean wifiOnly;
    boolean replaced;
    final boolean bt,trackers,gif,choose;
    final int count;
    final long created;
    String state="上次传输中断";
    long done,total;
    BitSet selected;

    SavedTask(Intent intent){
        id=UUID.randomUUID().toString();created=System.currentTimeMillis();
        source=intent.getStringExtra("url");name=intent.getStringExtra("name");
        bt=intent.getBooleanExtra("bt",false);trackers=intent.getBooleanExtra("extraTrackers",false);
        gif=intent.getBooleanExtra("gif",true);choose=intent.getBooleanExtra("choose",false);
        count=intent.getIntExtra("count",128);
        tree=text(intent,"tree");
        customName=DownloadName.clean(text(intent,"customName"));
        sha256=text(intent,"sha256").toLowerCase(Locale.ROOT);
        limitBps=Math.max(0,intent.getLongExtra("limitBps",0));
        budget=Math.max(0,intent.getLongExtra("budget",0));
        wifiOnly=intent.getBooleanExtra("wifiOnly",false);
        priority=intent.getIntExtra("priority",-1);
    }
    private static String text(Intent i,String key){
        String value=i.getStringExtra(key);
        return value==null?"":value.trim();
    }
    SavedTask(String id,String value)throws JSONException{
        this.id=id;
        JSONArray a=new JSONArray(value);
        source=a.getString(0);name=a.getString(1);bt=a.getBoolean(2);trackers=a.getBoolean(3);
        gif=a.getBoolean(4);choose=a.getBoolean(5);count=a.getInt(6);created=a.getLong(7);
        state=a.getString(8);done=a.getLong(9);total=a.getLong(10);
        if(!a.isNull(11))selected=BitSet.valueOf(Base64.getDecoder().decode(a.getString(11)));
        tree=a.optString(12,"");customName=a.optString(13,"");sha256=a.optString(14,"");
        limitBps=Math.max(0,a.optLong(15));budget=Math.max(0,a.optLong(16));used=Math.max(0,a.optLong(17));
        wifiOnly=a.optBoolean(18);priority=a.optInt(19,-1);replaced=a.optBoolean(20);
    }
    static boolean validDirect(String url){
        if(url==null||url.length()>16000)return false;
        try{
            URI uri=URI.create(url);
            String host=uri.getHost();
            return ("http".equals(uri.getScheme())||"https".equals(uri.getScheme()))&&host!=null
                &&uri.getUserInfo()==null&&uri.getPort()!=0&&uri.getPort()<=65535
                &&!host.matches("(?i)(.*\\.)?(x|twitter)\\.com")
                &&!uri.getPath().matches("(?i).*\\.(m3u8|mpd|torrent)")&&XMedia.direct(url)==null;
        }catch(IllegalArgumentException e){return false;}
    }
    // History must never retain signed links, query strings or torrent sources.
    static String fingerprint(String url){
        if(url==null||url.isEmpty())return "";
        try{
            byte[] bytes=MessageDigest.getInstance("SHA-256").digest(url.getBytes(StandardCharsets.UTF_8));
            StringBuilder key=new StringBuilder(64);
            for(byte b:bytes)key.append(Character.forDigit((b&255)>>>4,16)).append(Character.forDigit(b&15,16));
            return key.toString();
        }catch(NoSuchAlgorithmException e){throw new AssertionError(e);}
    }
    boolean canReplace(){return !bt&&validDirect(source);}
    void replaceSource(String url){
        if(!canReplace()||!validDirect(url))throw new IllegalArgumentException("请填写新的 HTTP(S) 文件直链");
        if(!source.equals(url)){
            source=url;replaced=true;state="已换链，继续时将校验断点";
        }
    }
    boolean acceptsNetwork(boolean connected,boolean wifi){
        return connected&&(!wifiOnly||wifi);
    }
    // Keep the first five fields readable by older versions. File rows include
    // the relative path, content URI, size and actual display name after collisions.
    JSONArray completed(String title,String state,String uri,long bytes,JSONArray playable,
                        JSONArray files,String digest){
        return new JSONArray().put(title).put(state).put(uri).put(bytes)
            .put(playable==null||playable.length()==0?JSONObject.NULL:playable)
            .put(files).put(tree).put(System.currentTimeMillis()).put(digest).put(fingerprint(source));
    }
    // Incoming X attachments are in publication order. History is newest first.
    static JSONArray prependHistory(List<JSONArray> incoming,JSONArray existing){
        JSONArray next=new JSONArray();
        for(int i=incoming.size()-1;i>=0&&next.length()<HISTORY_LIMIT;i--)next.put(incoming.get(i));
        for(int i=0;i<existing.length()&&next.length()<HISTORY_LIMIT;i++)next.put(existing.opt(i));
        return next;
    }
    File dir(Context c){return new File(c.getNoBackupFilesDir(),"parts/"+id);}
    File metadata(Context c){return new File(dir(c),"source.torrent");}
    File pending(Context c){return new File(dir(c),"pending-uris");}
    boolean needsSelection(){return state.equals("待选择文件");}
    static SharedPreferences prefs(Context c){return c.getSharedPreferences("unfinished",Context.MODE_PRIVATE);}
    String encode(){
        JSONArray a=new JSONArray().put(source).put(name).put(bt).put(trackers).put(gif).put(choose)
                .put(count).put(created).put(state).put(done).put(total);
        a.put(selected==null?JSONObject.NULL:Base64.getEncoder().encodeToString(selected.toByteArray()));
        return a.put(tree).put(customName).put(sha256).put(limitBps).put(budget).put(used)
            .put(wifiOnly).put(priority).put(replaced).toString();
    }
    void save(Context c){
        prefs(c).edit().putString(id,encode()).apply();
    }
    static SavedTask load(Context c,String id){
        String raw=prefs(c).getString(id,null);
        if(raw==null)return null;
        try{return new SavedTask(id,raw);}
        catch(JSONException|IllegalArgumentException e){return null;}
    }
    static List<SavedTask> waiting(Context c){
        List<SavedTask> result=new ArrayList<>();
        for(String id:prefs(c).getAll().keySet()){
            if(DownloadService.active.containsKey(id))continue;
            SavedTask t=load(c,id);
            if(t!=null)result.add(t);
        }
        result.sort(Comparator.comparingLong(t->t.created));
        return result;
    }
    void releaseGrant(Context c){
        if(!source.startsWith("content:"))return;
        for(String other:prefs(c).getAll().keySet()){
            if(id.equals(other))continue;
            SavedTask task=load(c,other);
            if(task!=null&&source.equals(task.source)&&!task.metadata(c).isFile())return;
        }
        try{c.getContentResolver().releasePersistableUriPermission(Uri.parse(source),Intent.FLAG_GRANT_READ_URI_PERMISSION);}
        catch(SecurityException ignored){}
    }
    void forget(Context c){
        prefs(c).edit().remove(id).apply();
        releaseGrant(c);
    }
}
