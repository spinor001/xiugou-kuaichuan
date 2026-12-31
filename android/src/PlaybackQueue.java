package io.github.spinor001.xiugou;

import android.content.Context;
import android.content.SharedPreferences;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.JSONArray;

/** Only a token and the selected item cross Binder. The fallback still opens if the process restarts. */
final class PlaybackQueue {
    private static final LinkedHashMap<String,PlaybackQueue> live=new LinkedHashMap<>();
    final String token=UUID.randomUUID().toString();
    final List<Item> items;
    private final Map<String,Item> byPath=new HashMap<>();
    int position;

    static final class Item {
        final String name,task;
        final int index;
        volatile String uri;
        Item(String name,String uri,String task,int index){
            this.name=name;this.uri=uri;this.task=task;this.index=index;
        }
        String key(){
            String current=uri;
            return id(current==null?task+"\n"+name:current);
        }
    }

    private static String id(String value){
        return UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8)).toString();
    }
    private PlaybackQueue(List<Item> items,int position){
        this.items=Collections.unmodifiableList(items);this.position=position;
        for(Item item:items)if(item.task!=null)byPath.put(item.name,item);
    }
    static PlaybackQueue local(JSONArray tracks,int selected){
        List<Item> media=new ArrayList<>();
        int position=-1;
        for(int i=0;i<tracks.length();i++){
            JSONArray row=tracks.optJSONArray(i);
            if(row==null)continue;
            String name=row.optString(0),uri=row.optString(1);
            if(!uri.startsWith("content://")||BtStream.Entry.mediaType(name)==null)continue;
            if(i==selected)position=media.size();
            media.add(new Item(name,uri,null,-1));
        }
        if(position<0)throw new IllegalArgumentException("选中的文件不可播放");
        return new PlaybackQueue(media,position);
    }
    static PlaybackQueue single(String name,String uri){
        return new PlaybackQueue(Collections.singletonList(new Item(name,uri,null,-1)),0);
    }
    static PlaybackQueue torrent(String task,int index){
        List<Item> media=new ArrayList<>();
        int position=-1;
        for(BtStream.Entry f:BtStream.list(task)){
            if(f.index==index)position=media.size();
            media.add(new Item(f.name,null,task,f.index));
        }
        return position<0?null:new PlaybackQueue(media,position);
    }
    static synchronized String retain(PlaybackQueue queue){
        live.put(queue.token,queue);
        while(live.size()>8)live.remove(live.keySet().iterator().next());
        return queue.token;
    }
    static synchronized PlaybackQueue find(String token){return live.get(token);}
    static synchronized void forget(String token){live.remove(token);}

    // Migrate the in-progress episode's bookmark once MediaStore has published
    // it. A running stream keeps its pinned descriptor; later episodes use content URIs.
    static synchronized void published(Context c,String task,String path,String uri){
        if(!uri.startsWith("content://")||BtStream.Entry.mediaType(path)==null)return;
        for(PlaybackQueue queue:live.values()){
            Item item=queue.byPath.get(path);
            if(item!=null&&task.equals(item.task))item.uri=uri;
        }
        migrate(c,task+"\n"+path,uri);
    }
    static synchronized void renamed(Context c,String before,String after){
        if(before.equals(after))return;
        for(PlaybackQueue queue:live.values())for(Item item:queue.items)
            if(before.equals(item.uri))item.uri=after;
        migrate(c,before,after);
    }
    private static void migrate(Context c,String source,String uri){
        if(c==null)return;
        SharedPreferences memory=c.getSharedPreferences(PlaybackState.FILE,0);
        String old=id(source),record=memory.getString(old,null);
        if(record!=null)memory.edit().remove(old).putString(id(uri),record).apply();
    }
}
