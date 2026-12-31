package io.github.spinor001.xiugou;

import android.content.*;
import android.net.Uri;
import java.io.File;
import java.util.*;
import org.json.*;

/** Incomplete tasks only. A process death leaves a paused entry, never an implicit BT restart. */
final class SavedTask {
    final String id,source,name;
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
    }
    private SavedTask(String id,String value)throws JSONException{
        this.id=id;
        JSONArray a=new JSONArray(value);
        source=a.getString(0);name=a.getString(1);bt=a.getBoolean(2);trackers=a.getBoolean(3);
        gif=a.getBoolean(4);choose=a.getBoolean(5);count=a.getInt(6);created=a.getLong(7);
        state=a.getString(8);done=a.getLong(9);total=a.getLong(10);
        if(!a.isNull(11))selected=BitSet.valueOf(Base64.getDecoder().decode(a.getString(11)));
    }
    File dir(Context c){return new File(c.getNoBackupFilesDir(),"parts/"+id);}
    File metadata(Context c){return new File(dir(c),"source.torrent");}
    File pending(Context c){return new File(dir(c),"pending-uris");}
    boolean needsSelection(){return state.equals("待选择文件");}
    static SharedPreferences prefs(Context c){return c.getSharedPreferences("unfinished",Context.MODE_PRIVATE);}
    void save(Context c){
        JSONArray a=new JSONArray().put(source).put(name).put(bt).put(trackers).put(gif).put(choose)
                .put(count).put(created).put(state).put(done).put(total);
        if(selected!=null)a.put(Base64.getEncoder().encodeToString(selected.toByteArray()));
        prefs(c).edit().putString(id,a.toString()).apply();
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
