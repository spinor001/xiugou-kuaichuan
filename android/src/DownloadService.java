package io.github.spinor001.xiugou;

import android.app.*;
import android.content.*;
import android.net.*;
import android.os.*;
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
    static final String FOLDER=Environment.DIRECTORY_DOWNLOADS+"/修狗快传";
    final ThreadPoolExecutor pool=(ThreadPoolExecutor)Executors.newFixedThreadPool(2);
    final Handler main=new Handler(Looper.getMainLooper());
    int lastStart;
    private ConnectivityManager networks;
    private boolean monitoring,destroyed;
    private final ConnectivityManager.NetworkCallback changes=new ConnectivityManager.NetworkCallback(){
        @Override public void onLost(Network n){main.post(DownloadService.this::reviewNetwork);}
        @Override public void onAvailable(Network n){main.post(DownloadService.this::reviewNetwork);}
        @Override public void onCapabilitiesChanged(Network n,NetworkCapabilities caps){
            main.post(DownloadService.this::reviewNetwork);
        }
    };
    // Transfer keeps its own validated byte ranges. These snapshots are for the task list only.
    private final Runnable checkpoint=new Runnable(){
        public void run(){
            if(destroyed)return;
            reviewNetwork();
            for(Job j:active.values()){
                if(j.owner!=DownloadService.this||j.sealed||!j.submitted)continue;
                long done=j.tx.done.get(),total=j.tx.total,used=j.tx.used.get();
                if(done==j.task.done&&total==j.task.total&&used==j.task.used)continue;
                j.task.used=used;
                if(done!=0||total>0){j.task.done=done;j.task.total=total;}
                j.task.save(DownloadService.this);
            }
            refreshNotification();
            main.postDelayed(this,2500);
        }
    };
    static final class Job {
        final SavedTask task;
        final Transfer tx=new Transfer();
        final DownloadService owner;
        final Runnable runner;
        volatile String name;
        final JSONArray media=new JSONArray(),files=new JSONArray();
        TaskOutput output;
        volatile boolean pause,discard,sealed,networkStop,networkDone,submitted;
        String verified="";
        final long[] rates=new long[24];
        long previous,stamp;
        Job(DownloadService owner,SavedTask task){
            this.owner=owner;this.task=task;name=task.customName.isEmpty()?task.name:task.customName;
            tx.used.set(task.used);
            tx.externalTree=!task.tree.isEmpty();
            tx.allowReplacement=task.replaced;
            tx.limitBps=task.limitBps;tx.priority=task.priority;tx.budget=task.budget;
            runner=()->owner.runJob(this);
        }
        void setPolicy(long limitBps,long budget,boolean wifiOnly,int priority){
            task.limitBps=tx.limitBps=Math.max(0,limitBps);
            task.budget=tx.budget=Math.max(0,budget);
            task.wifiOnly=wifiOnly;task.priority=tx.priority=priority;
            task.used=tx.used.get();task.save(owner);
            owner.reviewNetwork();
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
            if(sealed||pause||discard)return;
            discard=remove;pause=!remove;
            if(!tx.cancelled)tx.cancel();
            if(!submitted||owner.pool.remove(runner))owner.finish(this,"已暂停","");
        }
        synchronized void beginPublication()throws IOException{
            tx.check();sealed=true;
        }
    }
    public IBinder onBind(Intent i){return null;}
    public void onCreate(){
        super.onCreate();
        networks=getSystemService(ConnectivityManager.class);
        try{networks.registerDefaultNetworkCallback(changes,main);monitoring=true;}
        catch(RuntimeException ignored){/* periodic capability checks remain enabled */}
        main.postDelayed(checkpoint,2500);
        NotificationManager nm=getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL,"下载任务",NotificationManager.IMPORTANCE_LOW));
        File root=new File(getNoBackupFilesDir(),"parts");
        File[] stale=root.listFiles();
        if(stale!=null)for(File f:stale)
            if(!SavedTask.prefs(this).contains(f.getName())&&!active.containsKey(f.getName()))
                pool.execute(()->clean(f));
    }
    // Wait outside the download pool. A Wi-Fi-only queue must not occupy a slot
    // needed by a task that is allowed to use another network.
    private boolean allowed(SavedTask task){
        Network network=networks.getActiveNetwork();
        NetworkCapabilities caps=network==null?null:networks.getNetworkCapabilities(network);
        return task.acceptsNetwork(caps!=null,caps!=null&&caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI));
    }
    private void dispatch(Job j){
        if(j.owner!=this||j.sealed||j.pause||j.discard||j.networkStop||j.networkDone||destroyed)return;
        boolean online=allowed(j.task);
        if(!j.submitted){
            if(!online){
                j.tx.phase=j.task.wifiOnly?"等待 Wi-Fi 网络":"等待网络恢复";
                j.tx.done.set(j.task.done);j.tx.total=j.task.total;j.tx.restoredBytes=j.task.done;
                return;
            }
            j.tx.phase="排队中";
            j.submitted=true;
            pool.execute(j.runner);
        }else if(!online){
            synchronized(j){
                if(j.sealed||j.networkDone||j.tx.cancelled)return;
                j.networkStop=true;j.tx.phase="正在保存断点";j.tx.cancel();
                if(pool.remove(j.runner))finish(j,"等待网络恢复","");
            }
        }
    }
    private void reviewNetwork(){
        if(!destroyed)for(Job j:new ArrayList<>(active.values()))dispatch(j);
    }
    private PendingIntent manage(){
        return PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_IMMUTABLE);
    }
    private PendingIntent action(SavedTask task,String op){
        Intent i=new Intent(this,DownloadService.class).putExtra(op,task.id)
            .setData(Uri.parse("xiugou-task://"+op+"/"+task.id));
        return op.equals("resume")?PendingIntent.getForegroundService(this,0,i,PendingIntent.FLAG_IMMUTABLE):
            PendingIntent.getService(this,0,i,PendingIntent.FLAG_IMMUTABLE);
    }
    private Notification.Builder notice(String title,String text){
        return new Notification.Builder(this,CHANNEL).setContentTitle(title).setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download).setContentIntent(manage()).setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE);
    }
    private Notification foreground(){
        Job j=active.values().iterator().next();
        for(Job current:active.values())if(current.submitted&&!current.tx.cancelled&&!current.sealed){
            j=current;
            break;
        }
        Notification.Builder n=notice("修狗快传 · "+active.size()+" 个任务",j.name+" · "+j.tx.phase)
            .setOngoing(true).setCategory(Notification.CATEGORY_PROGRESS);
        long total=j.tx.total;
        if(total>0)n.setProgress(100,(int)Math.min(100,j.tx.done.get()*100.0/total),false);
        if(!j.sealed&&!j.tx.cancelled)
            n.addAction(android.R.drawable.ic_media_pause,"暂停",action(j.task,"pause"));
        return n.addAction(android.R.drawable.ic_menu_manage,"管理任务",manage()).build();
    }
    private void refreshNotification(){
        if(!destroyed&&!active.isEmpty()){
            try{getSystemService(NotificationManager.class).notify(1,foreground());}
            catch(SecurityException ignored){}
        }
    }
    private void resultNotice(Job j,String state){
        if(destroyed)return;
        Notification.Builder n=notice(state,j.name).setAutoCancel(true);
        boolean resumable=!j.discard&&!state.equals("已完成")&&!j.task.needsSelection()&&!state.contains("预算");
        if(resumable)
            n.addAction(android.R.drawable.ic_media_play,"继续",action(j.task,"resume"));
        n.addAction(android.R.drawable.ic_menu_manage,"管理任务",manage());
        try{getSystemService(NotificationManager.class).notify(resumable?j.task.id:null,2,n.build());}
        catch(SecurityException ignored){}
    }
    public int onStartCommand(Intent i,int flags,int startId){
        lastStart=startId;
        if(i==null){if(active.isEmpty())stopSelfResult(startId);return START_NOT_STICKY;}
        String pause=i.getStringExtra("pause");
        if(pause!=null){
            Job j=active.get(pause);
            if(j!=null)j.stop(false);
            else if(active.isEmpty())stopSelfResult(startId);
            return START_NOT_STICKY;
        }
        String resume=i.getStringExtra("resume");
        SavedTask task=resume==null?new SavedTask(i):SavedTask.load(this,resume);
        if(resume!=null)getSystemService(NotificationManager.class).cancel(resume,2);
        if(task!=null&&!active.containsKey(task.id)&&!task.needsSelection()){
            task.state="上次传输中断";task.save(this);
            Job j=new Job(this,task);
            active.put(task.id,j);
            startForeground(1,foreground());dispatch(j);
        }else if(active.isEmpty())stopSelfResult(startId);
        return START_NOT_STICKY;
    }
    public void onDestroy(){
        destroyed=true;
        if(monitoring)networks.unregisterNetworkCallback(changes);
        main.removeCallbacks(checkpoint);
        for(Job j:new ArrayList<>(active.values()))if(j.owner==this)j.stop(false);
        pool.shutdown();super.onDestroy();
    }
    static void discard(Context c,SavedTask task){
        if(active.containsKey(task.id))return;
        c.getSystemService(NotificationManager.class).cancel(task.id,2);
        task.forget(c);
        Context app=c.getApplicationContext();
        new Thread(()->{
            TaskOutput.clearPending(app,task);
            clean(task.dir(app));
        },"remove-task").start();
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
                t.track(c);
            }
            try(InputStream in=c==null?getContentResolver().openInputStream(Uri.parse(source)):c.getInputStream()){
                if(in==null)throw new IOException("无法打开种子");
                ByteArrayOutputStream out=new ByteArrayOutputStream();
                byte[] buf=new byte[32768];int n;
                while((n=c==null?in.read(buf):t.readNetwork(in,buf,buf.length))!=-1){
                    t.check();if(out.size()+n>8*1024*1024)throw new IOException("种子文件超过 8 MiB");
                    out.write(buf,0,n);
                }
                return out.toByteArray();
            }
        }finally{if(c!=null)t.close(c);}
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
                    }catch(Transfer.BudgetExceeded budget){throw budget;}
                    catch(IOException ex){t.check();error=safe(ex.getMessage());}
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
                main.post(()->saveHistory(this,SavedTask.prependHistory(history,history(this))));
            }
        }
        if(!failures.isEmpty())throw new IOException("已保存 "+history.size()+" 个文件，"+failures.get(0));
        if(history.size()>1)j.name="X 媒体 · "+history.size()+" 个文件";
    }

    private JSONArray publishMedia(File f,String name,Job j,String note)throws IOException{
        try{
            Uri uri=j.output.save(f,name,j.tx);
            j.tx.check();j.output.commit();
            String actual=ApkFiles.displayName(getContentResolver(),uri,name);
            JSONArray files=new JSONArray().put(new JSONArray().put(actual).put(uri.toString()).put(f.length()).put(actual));
            return j.task.completed(actual,note,uri.toString(),f.length(),null,files,"");
        }finally{j.output.abort();}
    }

    private void runJob(Job j){
        SavedTask task=j.task;
        File dir=task.dir(this);
        String source=task.source;
        String result="已完成",link="";
        try{
            j.tx.check();
            if(!allowed(task)){j.networkStop=true;throw new InterruptedIOException();}
            if(task.budget>0&&task.used>=task.budget)throw new Transfer.BudgetExceeded();
            if(!task.sha256.isEmpty()&&!task.sha256.matches("(?i)[0-9a-f]{64}"))
                throw new IOException("SHA-256 应为 64 位十六进制字符");
            if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException("无法创建临时目录");
            j.output=new TaskOutput(this,task);
            TaskOutput.clearPending(this,task);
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
                    if(!task.sha256.isEmpty())throw new IOException("多媒体任务请在保存后逐项校验");
                    j.tx.phase="解析 X 媒体";
                    downloadMedia(j,dir,direct==null?XMedia.resolve(m):Collections.singletonList(direct));
                    link=null;
                    return;
                }
                File tmp=new File(dir,"download");
                if(AdaptiveMedia.supports(source)){
                    AdaptiveMedia.download(j.tx,source,dir,tmp,task.count);
                    j.tx.total=tmp.length();j.tx.done.set(tmp.length());
                    j.name=DownloadName.customize(task.name,task.customName,true);
                }else{
                    DownloadName hints=j.tx.download(source,tmp,task.count);
                    j.tx.check();
                    j.tx.phase="识别文件类型";
                    j.name=ApkFiles.resolve(this,tmp,hints,task.name,task.customName);
                }
                files=Collections.singletonList(tmp);
            }
            j.networkDone=true;
            if(!task.sha256.isEmpty()){
                if(files.size()!=1)throw new IOException("多文件任务请在保存后逐项校验");
                try{j.verified=j.tx.verify(files.get(0),task.sha256);}
                catch(IOException e){
                    if(!task.bt&&!j.tx.cancelled){
                        Files.deleteIfExists(new File(dir,"download.resume").toPath());
                        clean(new File(dir,"adaptive-parts"));
                    }
                    throw e;
                }
            }
            j.tx.phase="保存到下载目录";
            for(File file:files){
                j.tx.check();
                String path=task.bt?payload.toPath().relativize(file.toPath()).toString():j.name;
                String dest=files.size()>1?"BT-"+task.id.substring(0,8)+"/"+path:path;
                Uri uri=j.output.save(file,dest,j.tx);
                String actual=ApkFiles.displayName(getContentResolver(),uri,new File(dest).getName());
                String display=path.substring(0,path.lastIndexOf('/')+1)+actual;
                j.files.put(new JSONArray().put(display).put(uri.toString()).put(file.length()).put(actual));
                if(files.size()>1&&PlayerActivity.supports(display))
                    j.media.put(new JSONArray().put(display).put(uri.toString()));
            }
            j.beginPublication();
            j.output.commit();
            if(files.size()==1){
                JSONArray file=j.files.getJSONArray(0);
                link=file.getString(1);j.name=file.getString(3);
            }else link="downloads";
            if(task.bt){
                for(int k=0;k<files.size();k++){
                    String relative=payload.toPath().relativize(files.get(k).toPath()).toString();
                    if(PlayerActivity.supports(relative)){
                        try{PlaybackQueue.published(this,task.id,relative,j.files.optJSONArray(k).optString(1));}
                        catch(RuntimeException ignored){/* playback state cannot roll back a committed file */}
                    }
                }
            }
        }catch(Swarm.SelectionRequired e){
            result="待选择文件";
        }catch(Transfer.BudgetExceeded quota){
            result="已暂停 · "+quota.getMessage();
        }catch(Exception|LinkageError e){
            if(!j.networkDone&&!j.tx.cancelled&&!allowed(task)&&e instanceof IOException)j.networkStop=true;
            result=j.tx.cancelled?"已暂停":"下载失败 · "+failure(e);
        }finally{
            if(j.output!=null)j.output.abort();
            synchronized(j){
                j.sealed=true;
                if(j.pause)result="已暂停";
                if(j.discard)result="已取消";
            }
            if(task.bt&&(j.tx.cancelled||!result.equals("已完成")))BtStream.stop(task.id);
            if(result.equals("已完成")||j.discard)clean(dir);
            String state=result,uri=link;
            main.post(()->finish(j,state,uri));
        }
    }
    static String safe(String s){
        return s==null?"网络或存储错误":s.replaceAll("https?://\\S+","链接").substring(0,Math.min(80,s.replaceAll("https?://\\S+","链接").length()));
    }
    private static String failure(Throwable error){
        if(error instanceof LinkageError)return "下载引擎加载失败";
        if(error instanceof SecurityException)return "目录授权已失效，请重新选择保存目录";
        if(error instanceof UnknownHostException)return "无法解析服务器地址，请检查网络或替换直链";
        if(error instanceof java.net.SocketTimeoutException)return "连接超时，可稍后继续";
        if(error instanceof javax.net.ssl.SSLException)return "HTTPS 证书或连接异常，请检查网址及系统时间";
        if(error instanceof java.net.ConnectException)return "无法连接服务器，请检查网络";
        String s=error.getMessage();
        if(s==null)return "请检查链接、网络和存储空间";
        if(s.contains("HTTP 403")||s.contains("HTTP 401"))return "链接已失效或无权访问，请检查来源或替换直链";
        if(s.contains("HTTP 404"))return "文件不存在（HTTP 404），请检查地址";
        if(s.contains("ENOSPC"))return "设备空间不足，请清理后继续";
        return error instanceof IOException?safe(s):"请检查链接、种子格式或保存目录";
    }
    static JSONArray history(Context c){
        try{return new JSONArray(c.getSharedPreferences("jobs",0).getString("history","[]"));}
        catch(JSONException e){return new JSONArray();}
    }
    static void saveHistory(Context c,JSONArray items){
        c.getSharedPreferences("jobs",0).edit().putString("history",items.toString()).apply();
    }
    static void renamed(Context c,Uri uri,String name){renamed(c,uri,uri,name);}
    static void renamed(Context c,Uri before,Uri after,String name){
        JSONArray items=history(c);
        try{
            for(int i=0;i<items.length();i++){
                JSONArray item=items.optJSONArray(i);
                if(item==null)continue;
                if(before.toString().equals(item.optString(2))){
                    item.put(0,name);item.put(2,after.toString());
                }
                for(int slot:new int[]{4,5}){
                    JSONArray files=item.optJSONArray(slot);
                    if(files==null)continue;
                    for(int k=0;k<files.length();k++){
                        JSONArray file=files.optJSONArray(k);
                        if(file==null||!before.toString().equals(file.optString(1)))continue;
                        String path=file.optString(0);
                        file.put(0,path.substring(0,path.lastIndexOf('/')+1)+name);
                        file.put(1,after.toString());
                        if(slot==5)file.put(3,name);
                    }
                }
            }
            saveHistory(c,items);
        }catch(JSONException invalid){/* leave the original history untouched */}
    }
    private void finish(Job j,String state,String uri){
        SavedTask task=j.task;
        if(active.get(task.id)!=j)return;
        active.remove(task.id);
        task.used=j.tx.used.get();
        if(j.networkStop&&!j.pause&&!j.discard&&!destroyed&&!state.equals("已完成")&&!state.equals("待选择文件")){
            if(j.tx.total>0||j.tx.done.get()>0){
                task.done=j.tx.done.get();task.total=j.tx.total;
            }
            task.state="网络中断，等待继续";
            task.save(this);
            Job next=new Job(this,task);
            active.put(task.id,next);dispatch(next);refreshNotification();
            return;
        }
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
            JSONArray item=task.completed(j.name,state,uri,j.tx.done.get(),j.media,j.files,j.verified);
            saveHistory(this,SavedTask.prependHistory(Collections.singletonList(item),history(this)));
        }
        if(active.isEmpty()){
            if(stopSelfResult(lastStart))stopForeground(STOP_FOREGROUND_REMOVE);
        }else refreshNotification();
        resultNotice(j,state);
    }
}
