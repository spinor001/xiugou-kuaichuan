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
    final ExecutorService pool=Executors.newFixedThreadPool(2);
    final Handler main=new Handler(Looper.getMainLooper());
    int lastStart;
    static class Job {
        final Transfer tx=new Transfer();
        final String id=UUID.randomUUID().toString();
        volatile String name;
        long previous,stamp;
        Job(String name){this.name=name;}
        long rate(){
            long now=SystemClock.elapsedRealtime(),n=tx.done.get();
            long speed=stamp==0?0:Math.max(0,n-previous)*1000/Math.max(1,now-stamp);
            stamp=now;previous=n;return speed;
        }
    }
    public IBinder onBind(Intent i){return null;}
    public void onCreate(){
        super.onCreate();
        NotificationManager nm=getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL,"下载任务",NotificationManager.IMPORTANCE_LOW));
        File root=new File(getNoBackupFilesDir(),"parts");
        File[] stale=root.listFiles();
        if(stale!=null)for(File f:stale)pool.execute(()->clean(f));
    }
    private Notification notification(String title,String text){
        PendingIntent pi=PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this,CHANNEL).setContentTitle(title).setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download).setContentIntent(pi).setOnlyAlertOnce(true).build();
    }
    public int onStartCommand(Intent i,int flags,int startId){
        lastStart=startId;
        Job j=new Job(i.getStringExtra("name"));
        active.put(j.id,j);
        startForeground(1,notification("修狗快传 · "+active.size()+" 个任务","点击查看进度或取消下载"));
        pool.execute(()->runJob(j,i));
        return START_NOT_STICKY;
    }
    public void onDestroy(){
        for(Job j:active.values())j.tx.cancel();
        pool.shutdownNow();active.clear();super.onDestroy();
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
    private void downloadMedia(Job j,Intent request,File dir,List<XMedia.Item> items)throws Exception{
        Transfer t=j.tx;
        List<JSONArray> history=new ArrayList<>();
        List<String> failures=new ArrayList<>();
        try{
            for(XMedia.Item item:items){
                t.check();
                j.name=item.stem;
                File tmp=new File(dir,"payload.mp4");
                String ext=null;
                String error="没有可用的图片或 MP4，流媒体请使用桌面版";
                for(String url:item.urls){
                    t.check();
                    try{
                        t.done.set(0); t.total=0;
                        t.download(url,tmp,request.getIntExtra("count",8));
                        ext=XMedia.extension(tmp);
                        break;
                    }catch(IOException ex){t.check();error=safe(ex.getMessage());}
                }
                if(ext==null){failures.add(item.stem+" · "+error);continue;}
                String name=item.stem+ext;
                j.name=name;
                String note="已完成";
                File gif=null;
                if(item.animated&&ext.equals(".mp4")&&request.getBooleanExtra("gif",true)){
                    gif=new File(dir,item.stem+".gif");
                    try{GifCopy.convert(tmp,gif,t);}
                    catch(IOException ex){
                        t.check();gif=null;
                        note="已保存 MP4 · GIF 未生成："+safe(ex.getMessage());
                    }
                }
                t.phase="保存 X 媒体";
                try{
                    history.add(publishMedia(tmp,name,t,note));
                    if(gif!=null)history.add(publishMedia(gif,gif.getName(),t,"已生成 GIF"));
                }catch(IOException e){t.check();failures.add(name+" · "+safe(e.getMessage()));}
                finally{tmp.delete();if(gif!=null)gif.delete();}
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

    private JSONArray publishMedia(File f,String name,Transfer tx,String note)throws IOException{
        List<Uri> pending=new ArrayList<>();
        try{
            save(f,name,pending,tx);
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
    private void runJob(Job j,Intent i){
        File dir=new File(getNoBackupFilesDir(),"parts/"+j.id);
        String source=i.getStringExtra("url");
        String result="已完成",link="";
        List<Uri> pending=new ArrayList<>();
        try{
            j.tx.check();
            if(!dir.mkdirs())throw new IOException("无法创建临时目录");
            List<File> files;
            boolean bt=i.getBooleanExtra("bt",false);
            if(bt){
                j.tx.phase="读取种子";
                byte[] bytes=source.startsWith("magnet:")?null:metadata(source,j.tx);
                files=Swarm.download(j.tx,dir,source,bytes,i.getBooleanExtra("extraTrackers",false));
                j.name=files.size()==1?files.get(0).getName():"BT · "+files.size()+" 个文件";
            }else{
                Matcher m=MainActivity.POST.matcher(source);
                XMedia.Item direct=XMedia.direct(source);
                if(m.matches()||direct!=null){
                    j.tx.phase="解析 X 媒体";
                    downloadMedia(j,i,dir,direct==null?XMedia.resolve(m):Collections.singletonList(direct));
                    link=null; // already recorded individual files
                    return;
                }
                File tmp=new File(dir,"download");
                j.tx.download(source,tmp,i.getIntExtra("count",8));
                files=Collections.singletonList(tmp);
            }
            j.tx.phase="保存到下载目录";
            for(File file:files){
                j.tx.check();
                String relative=bt?dir.toPath().relativize(file.toPath()).toString():j.name;
                if(files.size()>1)relative="BT-"+j.id.substring(0,8)+"/"+relative;
                save(file,relative,pending,j.tx);
            }
            ContentValues values=new ContentValues();values.put(MediaStore.MediaColumns.IS_PENDING,0);
            for(Uri uri:pending)if(getContentResolver().update(uri,values,null,null)!=1)throw new IOException("无法发布文件");
            link=files.size()==1?pending.get(0).toString():"downloads";
            pending.clear();
        }catch(Exception|LinkageError e){
            result=j.tx.cancelled?"已取消":e instanceof LinkageError?"BT 引擎加载失败":
                e instanceof IOException?"下载失败 · "+safe(e.getMessage()):"下载失败，请检查链接或种子";
        }finally{
            for(Uri uri:pending)try{getContentResolver().delete(uri,null,null);}catch(RuntimeException ignored){}
            clean(dir);
            String state=result,uri=link;
            main.post(()->finish(j,state,uri));
        }
    }
    static String safe(String s){
        return s==null?"网络或存储错误":s.replaceAll("https?://\\S+","链接").substring(0,Math.min(80,s.replaceAll("https?://\\S+","链接").length()));
    }
    private void save(File file,String relative,List<Uri> pending,Transfer tx)throws IOException{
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
        active.remove(j.id);
        if(uri!=null){
            JSONArray old=history(this),items=new JSONArray();
            items.put(new JSONArray().put(j.name).put(state).put(uri).put(j.tx.done.get()));
            for(int i=0;i<Math.min(59,old.length());i++)items.put(old.opt(i));
            getSharedPreferences("jobs",0).edit().putString("history",items.toString()).apply();
        }
        if(active.isEmpty()){
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelfResult(lastStart);
        }else getSystemService(NotificationManager.class).notify(1,notification("修狗快传 · "+active.size()+" 个任务","点击查看进度或取消下载"));
        getSystemService(NotificationManager.class).notify(2,notification(state,j.name));
    }
}
