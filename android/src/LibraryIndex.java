package io.github.spinor001.xiugou;

import java.io.*;
import java.security.*;
import java.util.*;
import org.json.*;

/** History slots 0..3 are common to all versions. Older BT rows may only have a playlist (4). */
final class LibraryIndex {
    static final String[] TYPES={"全部分类","视频","音频","图片","应用包","压缩包","文档","其他"};
    static final String[] ORDER={"最近下载","最早下载","文件名","从大到小","从小到大"};
    static final class Item {
        final String path,name,uri,tree,expected,legacy,group;
        final long bytes,completed;
        final int category,order;
        final JSONArray tracks;
        int track=-1;
        Item(JSONArray receipt,JSONArray file,JSONArray tracks,int order){
            path=file.optString(0);
            uri=file.optString(1);
            name=file.optString(3,path.substring(path.lastIndexOf('/')+1));
            bytes=file.optLong(2,-1);
            tree=receipt.optString(6);completed=receipt.optLong(7);
            expected=receipt.optString(8);
            group=groupId(receipt);
            legacy=uri.equals("downloads")?receipt.toString():null;
            category=category(name);this.order=order;this.tracks=tracks;
        }
    }
    static String groupId(JSONArray receipt){
        return "task:"+receipt.optLong(7)+"/"+receipt.optString(9);
    }

    static int category(String name){
        String ext=DownloadName.extension(name);
        String media=BtStream.Entry.mediaType(name);
        if(media!=null)return media.startsWith("audio/")?2:1;
        if(ext.matches("jpg|jpeg|png|webp|gif|avif|bmp|heic|heif|svg|tiff"))return 3;
        if(ext.matches("apk|apks|apkm|xapk|aab|exe|msi|deb|dmg"))return 4;
        if(ext.matches("zip|7z|rar|tar|gz|bz2|xz|tgz|zst"))return 5;
        if(ext.matches("pdf|txt|docx?|xlsx?|pptx?|csv|epub|md|rtf|srt|ass|vtt|html?"))return 6;
        return 7;
    }
    static List<Item> read(JSONArray all){
        List<Item> items=new ArrayList<>();
        for(int i=0;i<all.length();i++){
            JSONArray row=all.optJSONArray(i);
            if(row==null)continue;
            JSONArray tracks=row.optJSONArray(4),files=row.optJSONArray(5);
            if(files==null||files.length()==0)files=tracks;
            if(files!=null&&files.length()>0){
                Map<String,Integer> playlist=new HashMap<>();
                if(tracks!=null)for(int k=0;k<tracks.length();k++){
                    JSONArray track=tracks.optJSONArray(k);
                    if(track!=null)playlist.put(track.optString(1),k);
                }
                for(int k=0;k<files.length();k++){
                    JSONArray f=files.optJSONArray(k);
                    if(f==null||!f.optString(1).startsWith("content://"))continue;
                    Item item=new Item(row,f,tracks,i);
                    item.track=playlist.getOrDefault(item.uri,-1);
                    items.add(item);
                }
            }else{
                String uri=row.optString(2);
                if(uri.equals("downloads")||uri.startsWith("content://"))
                    items.add(new Item(row,new JSONArray().put(row.optString(0)).put(uri).put(row.optLong(3,-1)),null,i));
            }
        }
        return items;
    }

    static List<Item> filter(List<Item> items,String query,int category,int order,String focus,Map<String,Integer> duplicates){
        String q=query.toLowerCase(Locale.ROOT).trim();
        List<Item> result=new ArrayList<>();
        for(Item item:items){
            if(focus!=null&&!focus.equals(item.uri)&&!focus.equals(item.group))continue;
            if(duplicates!=null&&!duplicates.containsKey(item.uri))continue;
            if(category>0&&item.category!=category)continue;
            if(item.path.toLowerCase(Locale.ROOT).contains(q)||item.name.toLowerCase(Locale.ROOT).contains(q))
                result.add(item);
        }
        Comparator<Item> sort;
        switch(order){
            case 1:sort=Comparator.comparingLong((Item a)->a.completed)
                    .thenComparing(Comparator.comparingInt((Item a)->a.order).reversed());break;
            case 2:sort=Comparator.comparing(a->a.name,String.CASE_INSENSITIVE_ORDER);break;
            case 3:sort=Comparator.comparingLong((Item a)->a.bytes).reversed();break;
            case 4:sort=Comparator.comparingLong(a->a.bytes<0?Long.MAX_VALUE:a.bytes);break;
            default:sort=Comparator.comparingLong((Item a)->a.completed).reversed().thenComparingInt(a->a.order);
        }
        if(duplicates!=null)sort=Comparator.comparingInt((Item a)->duplicates.get(a.uri)).thenComparing(sort);
        result.sort(sort);
        return result;
    }

    /** Called on the UI thread against the latest history; do not overwrite newly finished tasks. */
    static JSONArray without(JSONArray all,String uri,String legacy)throws JSONException{
        JSONArray kept=new JSONArray();
        boolean removedLegacy=false;
        for(int i=0;i<all.length();i++){
            JSONArray row=all.optJSONArray(i);
            if(row==null){kept.put(all.opt(i));continue;}
            if(legacy!=null){
                if(!removedLegacy&&legacy.equals(row.toString()))removedLegacy=true;
                else kept.put(row);
                continue;
            }
            if(!uri.startsWith("content://"))throw new JSONException("文件标识无效");
            if(uri.equals(row.optString(2)))continue;
            boolean drop=false;
            for(int slot:new int[]{4,5}){
                JSONArray files=row.optJSONArray(slot);
                if(files==null)continue;
                JSONArray next=new JSONArray();
                long size=0;
                for(int k=0;k<files.length();k++){
                    JSONArray f=files.optJSONArray(k);
                    if(f!=null&&uri.equals(f.optString(1)))continue;
                    next.put(files.opt(k));
                    if(f!=null)size+=Math.max(0,f.optLong(2));
                }
                if(next.length()==files.length())continue;
                row.put(slot,next.length()>0?next:JSONObject.NULL);
                if(slot==5){
                    drop=next.length()==0;
                    row.put(0,"BT · "+next.length()+" 个文件");row.put(3,size);
                }
            }
            if(!drop)kept.put(row);
        }
        return kept;
    }

    static String rename(String old,String typed)throws IOException{
        String proposed=typed.trim();
        String ext=DownloadName.extension(old);
        if(proposed.isEmpty()||!proposed.equals(DownloadName.clean(proposed)))
            throw new IOException("文件名为空、过长或含有不支持的字符");
        if(!ext.equals(DownloadName.extension(proposed)))
            throw new IOException("重命名时请保留原扩展名");
        return proposed;
    }

    interface Progress {void read(long bytes)throws IOException;}
    static String digest(InputStream input,long expectedSize,Progress progress)throws IOException{
        MessageDigest hash;
        try{hash=MessageDigest.getInstance("SHA-256");}
        catch(NoSuchAlgorithmException e){throw new IOException("系统不支持 SHA-256",e);}
        byte[] buffer=new byte[128*1024];
        long total=0;
        for(int n;(n=input.read(buffer))!=-1;){
            hash.update(buffer,0,n);total+=n;progress.read(total);
        }
        if(expectedSize>=0&&total!=expectedSize)throw new IOException("实际读取长度与文件大小不符，请重新检查文件");
        StringBuilder hex=new StringBuilder(64);
        for(byte b:hash.digest())hex.append(String.format(Locale.ROOT,"%02x",b&255));
        return hex.toString();
    }

    interface Source {
        String key();
        long bytes();
        String digest(Progress progress)throws IOException;
    }
    interface ScanProgress {void onRead(int stage,int total,long bytes)throws IOException;}
    static final class Matches {
        final Map<String,Integer> groups=new HashMap<>();
        int count,skipped;
    }
    static Matches duplicates(List<? extends Source> files,ScanProgress notify)throws IOException{
        Matches matches=new Matches();
        Set<String> seen=new HashSet<>();
        Map<Long,List<Source>> sizes=new LinkedHashMap<>();
        for(Source file:files){
            if(!seen.add(file.key()))continue;
            if(file.bytes()<0){matches.skipped++;continue;}
            sizes.computeIfAbsent(file.bytes(),k->new ArrayList<>()).add(file);
        }
        int total=sizes.values().stream().mapToInt(group->group.size()>1?group.size():0).sum();
        int current=0;
        for(List<Source> group:sizes.values()){
            if(group.size()<2)continue;
            Map<String,List<String>> byHash=new LinkedHashMap<>();
            for(Source file:group){
                final int stage=++current;
                notify.onRead(stage,total,0);
                try{
                    String hash=file.digest(bytes->notify.onRead(stage,total,bytes));
                    byHash.computeIfAbsent(hash,k->new ArrayList<>()).add(file.key());
                }catch(InterruptedIOException cancelled){throw cancelled;}
                catch(IOException|RuntimeException e){matches.skipped++;}
            }
            for(List<String> same:byHash.values())if(same.size()>1){
                int number=++matches.count;
                for(String uri:same)matches.groups.put(uri,number);
            }
        }
        return matches;
    }
}
