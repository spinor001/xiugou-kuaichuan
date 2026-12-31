package io.github.spinor001.xiugou;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.webkit.MimeTypeMap;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import org.json.*;

public class DownloadService extends Service {
    static final Map<String,Job> active=new LinkedHashMap<>();
    static final String CHANNEL="downloads";
    final ThreadPoolExecutor pool=(ThreadPoolExecutor)Executors.newFixedThreadPool(2);
    final Handler main=new Handler(Looper.getMainLooper());
    int lastStart;
    // Transfer keeps its own validated byte ranges. These snapshots are for the task list only.
    private final Runnable checkpoint=new Runnable(){
        public void run(){
            for(Job j:active.values()){
                if(j.owner!=DownloadService.this||j.sealed)continue;
                long done=j.tx.done.get(),total=j.tx.total;
                if(done<=0||done==j.task.done&&total==j.task.total)continue;
                j.task.done=done;j.task.total=total;
                j.task.save(DownloadService.this);
            }
            main.postDelayed(this,5000);
        }
    };
    static final class Job {
        final SavedTask task;
        final Transfer tx=new Transfer();
        final DownloadService owner;
        final Runnable runner;
        volatile String name;
        final JSONArray media=new JSONArray();
        volatile boolean pause,discard,sealed;
        final long[] rates=new long[24];
        long previous,stamp;
        Job(DownloadService owner,SavedTask task){
            this.owner=owner;this.task=task;name=task.name;
            runner=()->owner.runJob(this);
        }
        long rate(){
            long now=SystemClock.elapsedRealtime(),n=Math.max(0,tx.done.get()-tx.restoredBytes);
            if(stamp!=0&&now-stamp<750)return rates[rates.length-1];
            long speed=stamp==0?0:(long)(Math.max(0,n-previous)*1000.0/Math.max(1,now-stamp));
            stamp=now;previous=n;
            System.arraycopy(rates,1,rates,0,rates.length-1);
            rates[rates.length-1]=speed;
            return speed;
        }
        // Controls run on the main thread. Do not expose Resume until this worker is gone.
        synchronized void stop(boolean remove){
            if(sealed||tx.cancelled)return;
            discard=remove;pause=!remove;tx.cancel();
            if(owner.pool.remove(runner))owner.finish(this,"已暂停","");
        }
        synchronized void beginPublication()throws IOException{
            tx.check();sealed=true;
        }
    }
    public IBinder onBind(Intent i){return null;}
    public void onCreate(){
        super.onCreate();
        main.postDelayed(checkpoint,5000);
        NotificationManager nm=getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL,"下载任务",NotificationManager.IMPORTANCE_LOW));
        File root=new File(getNoBackupFilesDir(),"parts");
        File[] stale=root.listFiles();
        if(stale!=null)for(File f:stale)
            if(!SavedTask.prefs(this).contains(f.getName())&&!active.containsKey(f.getName()))
                pool.execute(()->clean(f));
    }
    private Notification notification(String title,String text){
        PendingIntent pi=PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this,CHANNEL).setContentTitle(title).setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download).setContentIntent(pi).setOnlyAlertOnce(true).build();
    }
    public int onStartCommand(Intent i,int flags,int startId){
        lastStart=startId;
        String resume=i.getStringExtra("resume");
        SavedTask task=resume==null?new SavedTask(i):SavedTask.load(this,resume);
        if(task!=null&&!active.containsKey(task.id)){
            task.state="上次传输中断";task.save(this);
            Job j=new Job(this,task);
            active.put(task.id,j);
            startForeground(1,notification("修狗快传 · "+active.size()+" 个任务","点击查看进度或暂停下载"));
            pool.execute(j.runner);
        }else if(active.isEmpty())stopSelfResult(startId);
        return START_NOT_STICKY;
    }
    public void onDestroy(){
        main.removeCallbacks(checkpoint);
        for(Job j:new ArrayList<>(active.values()))if(j.owner==this)j.stop(false);
        pool.shutdown();super.onDestroy();
    }
    static void discard(Context c,SavedTask task){
        if(active.containsKey(task.id))return;
        task.forget(c);
        Context app=c.getApplicationContext();
        new Thread(()->{
            clearPending(app,task);
            clean(task.dir(app));
        },"remove-task").start();
    }
    // MediaStore owns unfinished public copies separately from our private work directory.
    static void clearPending(Context c,SavedTask task){
        File journal=task.pending(c);
        if(!journal.isFile())return;
        try(DataInputStream in=new DataInputStream(new BufferedInputStream(new FileInputStream(journal)))){
            while(true){
                Uri uri=Uri.parse(in.readUTF());
                try{c.getContentResolver().delete(uri,MediaStore.MediaColumns.IS_PENDING+"=1",null);}
                catch(RuntimeException ignored){}
            }
        }catch(IOException endOrTruncated){/* keep any completed files */}
        journal.delete();
    }
    static void clean(File f){
        if(!Files.isSymbolicLink(f.toPath())){
            File[] children=f.listFiles();
            if(children!=null)for(File child:children)clean(child);
        }
        f.delete();
    }
    private byte[] metadata(String source,Transfer t)throws IOException{
        HttpURLConnection c=null;
        try{
            if(!source.startsWith("content:")){
                c=(HttpURLConnection)new URL(source).openConnection();
                c.setConnectTimeout(12000);c.setReadTimeout(20000);
            }
            try(InputStream in=c==null?getContentResolver().openInputStream(Uri.parse(source)):c.getInputStream()){
                if(in==null)throw new IOException("无法打开种子");
                ByteArrayOutputStream out=new ByteArrayOutputStream();
                byte[] buf=new byte[32768];int n;
                while((n=in.read(buf))!=-1){
                    t.check();if(out.size()+n>8*1024*1024)throw new IOException("种子文件超过 8 MiB");
                    out.write(buf,0,n);
                }
                return out.toByteArray();
            }
        }finally{if(c!=null)c.disconnect();}
    }
    // Each accepted attachment is published individually so an unavailable
    // neighbour cannot discard earlier pictures. Keep one openable history entry per file.
    private void downloadMedia(Job j,File dir,List<XMedia.Item> items)throws Exception{
        Transfer t=j.tx;
        List<JSONArray> history=new ArrayList<>();
        List<String> failures=new ArrayList<>();
        try{
            for(XMedia.Item item:items){
                t.check();
                j.name=item.stem;
                File tmp=new File(dir,item.stem+".mp4");
                File marker=new File(dir,item.stem+".published");
                if(marker.exists())continue;
                String ext=null;
                String error="没有可用的公开图片或视频";
                for(String url:item.urls){
                    t.check();
                    try{
                        t.done.set(0); t.total=0;
                        if(AdaptiveMedia.supports(url)){
                            File work=new File(dir,item.stem+"-vod");
                            if(!work.isDirectory()&&!work.mkdirs())throw new IOException("无法创建分片目录");
                            AdaptiveMedia.download(t,url,work,tmp,j.task.count);
                        }else t.download(url,tmp,j.task.count);
                        ext=XMedia.extension(tmp);
                        break;
                    }catch(IOException ex){t.check();error=safe(ex.getMessage());}
                }
                if(ext==null){failures.add(item.stem+" · "+error);continue;}
                String name=item.stem+ext;
                j.name=name;
                String note="已完成";
                File gif=null;
                if(item.animated&&ext.equals(".mp4")&&j.task.gif){
                    gif=new File(dir,item.stem+".gif");
                    try{GifCopy.convert(tmp,gif,t);}
                    catch(IOException ex){
                        t.check();gif=null;
                        note="已保存 MP4 · GIF 未生成："+safe(ex.getMessage());
                    }
                }
                t.phase="保存 X 媒体";
                try{
                    history.add(publishMedia(tmp,name,j,note));
                    if(gif!=null)history.add(publishMedia(gif,gif.getName(),j,"已生成 GIF"));
                    marker.createNewFile();
                    tmp.delete();if(gif!=null)gif.delete();
                }catch(IOException e){t.check();failures.add(name+" · "+safe(e.getMessage()));}
            }
        }finally{
            if(!history.isEmpty()){
                main.post(()->{
                    JSONArray old=history(this),next=new JSONArray();
                    for(int k=history.size()-1;k>=0;k--)next.put(history.get(k));
                    for(int k=0;k<old.length()&&next.length()<60;k++)next.put(old.opt(k));
                    getSharedPreferences("jobs",0).edit().putString("history",next.toString()).apply();
                });
            }
        }
        if(!failures.isEmpty())throw new IOException("已保存 "+history.size()+" 个文件，"+failures.get(0));
        if(history.size()>1)j.name="X 媒体 · "+history.size()+" 个文件";
    }

    private JSONArray publishMedia(File f,String name,Job j,String note)throws IOException{
        Transfer tx=j.tx;
        List<Uri> pending=new ArrayList<>();
        try{
            save(f,name,pending,j);
            tx.check();
            ContentValues values=new ContentValues();
            values.put(MediaStore.MediaColumns.IS_PENDING,0);
            Uri uri=pending.get(0);
            if(getContentResolver().update(uri,values,null,null)!=1)throw new IOException("无法发布文件");
            pending.clear();
            return new JSONArray().put(name).put(note).put(uri.toString()).put(f.length());
        }finally{
            for(Uri uri:pending)try{getContentResolver().delete(uri,null,null);}catch(RuntimeException ignored){}
        }
    }
    private void runJob(Job j){
        SavedTask task=j.task;
        File dir=task.dir(this);
        String source=task.source;
        String result="已完成",link="";
        List<Uri> pending=new ArrayList<>();
        try{
            j.tx.check();
            if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException("无法创建临时目录");
            clearPending(this,task);
            List<File> files;
            File payload=new File(dir,"payload");
            if(task.bt){
                j.tx.phase="读取种子";
                File cache=task.metadata(this);
                if(!source.startsWith("magnet:")&&!cache.isFile()){
                    byte[] bytes=metadata(source,j.tx);
                    File tmp=new File(dir,"source.tmp");
                    try(FileOutputStream out=new FileOutputStream(tmp)){out.write(bytes);out.getFD().sync();}
                    if(!tmp.renameTo(cache))throw new IOException("无法保存种子");
                    main.post(()->task.releaseGrant(this));
                }
                if(!payload.isDirectory()&&!payload.mkdirs())throw new IOException("无法创建 BT 目录");
                files=Swarm.download(j.tx,payload,source,cache,task.trackers,task.choose,task.selected,task.id);
                j.name=files.size()==1?files.get(0).getName():"BT · "+files.size()+" 个文件";
            }else{
                Matcher m=MainActivity.POST.matcher(source);
                XMedia.Item direct=XMedia.direct(source);
                if(m.matches()||direct!=null){
                    j.tx.phase="解析 X 媒体";
                    downloadMedia(j,dir,direct==null?XMedia.resolve(m):Collections.singletonList(direct));
                    link=null;
                    return;
                }
                File tmp=new File(dir,"download");
                if(AdaptiveMedia.supports(source)){
                    AdaptiveMedia.download(j.tx,source,dir,tmp,task.count);
                    j.tx.total=tmp.length();j.tx.done.set(tmp.length());
                }else j.tx.download(source,tmp,task.count);
                files=Collections.singletonList(tmp);
            }
            j.tx.phase="保存到下载目录";
            for(File file:files){
                j.tx.check();
                String relative=task.bt?payload.toPath().relativize(file.toPath()).toString():j.name;
                if(files.size()>1)relative="BT-"+task.id.substring(0,8)+"/"+relative;
                save(file,relative,pending,j);
                if(files.size()>1&&PlayerActivity.supports(relative))
                    j.media.put(new JSONArray().put(payload.toPath().relativize(file.toPath()).toString())
                        .put(pending.get(pending.size()-1).toString()));
            }
            j.beginPublication();
            ContentValues values=new ContentValues();values.put(MediaStore.MediaColumns.IS_PENDING,0);
            for(Uri uri:pending)if(getContentResolver().update(uri,values,null,null)!=1)throw new IOException("无法发布文件");
            link=files.size()==1?pending.get(0).toString():"downloads";
            pending.clear();
        }catch(Swarm.SelectionRequired e){
            result="待选择文件";
        }catch(Exception|LinkageError e){
            result=j.tx.cancelled?"已暂停":e instanceof LinkageError?"BT 引擎加载失败":
                e instanceof IOException?"下载失败 · "+safe(e.getMessage()):"下载失败，请检查链接或种子";
        }finally{
            for(Uri uri:pending)try{getContentResolver().delete(uri,null,null);}catch(RuntimeException ignored){}
            task.pending(this).delete();
            synchronized(j){
                j.sealed=true;
                if(j.pause)result="已暂停";
                if(j.discard)result="已取消";
            }
            if(task.bt&&j.tx.cancelled)BtStream.stop(task.id);
            if(result.equals("已完成")||j.discard)clean(dir);
            String state=result,uri=link;
            main.post(()->finish(j,state,uri));
        }
    }
    static String safe(String s){
        return s==null?"网络或存储错误":s.replaceAll("https?://\\S+","链接").substring(0,Math.min(80,s.replaceAll("https?://\\S+","链接").length()));
    }
    private void save(File file,String relative,List<Uri> pending,Job j)throws IOException{
        Transfer tx=j.tx;
        if(file.length()>file.getParentFile().getUsableSpace())throw new IOException("保存空间不足，请释放空间后重试");
        String name=new File(relative).getName();
        String ext=name.substring(name.lastIndexOf('.')+1).toLowerCase(Locale.ROOT);
        String mime=MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        ContentValues v=new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME,name);
        v.put(MediaStore.MediaColumns.MIME_TYPE,mime==null?"application/octet-stream":mime);
        v.put(MediaStore.MediaColumns.RELATIVE_PATH,"Download/修狗快传/"+relative.substring(0,relative.lastIndexOf('/')+1));
        v.put(MediaStore.MediaColumns.IS_PENDING,1);
        Uri uri=getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,v);
        if(uri==null)throw new IOException("无法保存文件");
        pending.add(uri);
        // Append one content URI per file; rewriting the full list is quadratic for large torrents.
        try(DataOutputStream journal=new DataOutputStream(new FileOutputStream(j.task.pending(this),true))){
            journal.writeUTF(uri.toString());
        }
        try(InputStream in=new FileInputStream(file);OutputStream out=getContentResolver().openOutputStream(uri)){
            if(out==null)throw new IOException("无法写入文件");
            byte[] buf=new byte[131072];int n;
            while((n=in.read(buf))!=-1){tx.check();out.write(buf,0,n);}
        }
    }
    static JSONArray history(Context c){
        try{return new JSONArray(c.getSharedPreferences("jobs",0).getString("history","[]"));}
        catch(JSONException e){return new JSONArray();}
    }
    private void finish(Job j,String state,String uri){
        SavedTask task=j.task;
        if(active.get(task.id)!=j)return;
        active.remove(task.id);
        if(j.discard){
            state="已取消";discard(this,task);
        }else if(!state.equals("已完成")){
            task.state=state;
            if(j.tx.total>0||j.tx.done.get()>0){
                task.done=j.tx.done.get();task.total=j.tx.total;
            }
            task.save(this);
        }else task.forget(this);
        if(state.equals("已完成")&&uri!=null){
            JSONArray old=history(this),items=new JSONArray();
            JSONArray entry=new JSONArray().put(j.name).put(state).put(uri).put(j.tx.done.get());
            if(j.media.length()>0)entry.put(j.media);
            items.put(entry);
            for(int i=0;i<Math.min(59,old.length());i++)items.put(old.opt(i));
            getSharedPreferences("jobs",0).edit().putString("history",items.toString()).apply();
        }
        if(active.isEmpty()){
            if(stopSelfResult(lastStart))stopForeground(STOP_FOREGROUND_REMOVE);
        }else getSystemService(NotificationManager.class).notify(1,notification("修狗快传 · "+active.size()+" 个任务","点击查看进度或暂停下载"));
        getSystemService(NotificationManager.class).notify(2,notification(state,j.name));
    }
}
