package io.github.spinor001.xiugou;

import android.app.*;
import android.content.*;
import android.graphics.drawable.GradientDrawable;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.net.Uri;
import android.os.*;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.content.pm.PackageManager;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.regex.*;
import org.json.*;

public class MainActivity extends Activity {
    private static final int BLUE=0xff285bea, INK=0xff162440, GREY=0xff526783;
    static final Pattern POST=XMedia.POST;
    private CheckBox gif;
    private final Handler timer=new Handler(Looper.getMainLooper());
    private boolean running;
    private int visibleHistory=10;
    private final Runnable tick=new Runnable(){public void run(){
        if(running||!DownloadService.active.isEmpty())refresh();
        timer.postDelayed(this,1250);
    }};
    private LinearLayout list;
    private EditText input;
    private Button add;
    private Spinner threads;
    private static final int[] CAPS={128,1,4,8,16,32,64};
    private TextView message;
    private TaskPreferences prefs;
    private Button notifyButton;
    private Uri checkingApk;
    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private GradientDrawable bg(int color){
        GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(14));return d;
    }
    private LinearLayout column(){
        LinearLayout v=new LinearLayout(this);v.setOrientation(LinearLayout.VERTICAL);return v;
    }
    private void put(LinearLayout parent,View v,int margin){
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);
        p.topMargin=dp(margin);parent.addView(v,p);
    }
    private TextView text(String s,int size,int color){
        TextView t=new TextView(this);t.setText(s);t.setTextSize(size);t.setTextColor(color);return t;
    }
    private Button button(String label,boolean main,View.OnClickListener action){
        Button b=new Button(this);b.setText(label);b.setTextSize(15);b.setAllCaps(false);
        b.setMinWidth(0);b.setMinimumWidth(0);b.setTextColor(main?0xffffffff:BLUE);
        b.setBackground(bg(main?BLUE:0xffe7eeff));b.setOnClickListener(action);return b;
    }
    private LinearLayout buttons(Button... buttons){
        LinearLayout group=new LinearLayout(this);
        for(Button b:buttons){
            LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,dp(48),1);
            if(group.getChildCount()>0)p.leftMargin=dp(7);
            group.addView(b,p);
        }
        return group;
    }
    public void onCreate(Bundle state){
        super.onCreate(state);
        prefs=new TaskPreferences(this,state,()->{message.setText(prefs.summary());refresh();});
        getWindow().setStatusBarColor(BLUE);
        ScrollView scroll=new ScrollView(this);scroll.setBackgroundColor(0xfff4f6fb);
        LinearLayout root=column();root.setPadding(dp(20),dp(20),dp(20),dp(36));scroll.addView(root);
        TextView title=text("  "+getApplicationInfo().loadLabel(getPackageManager()),24,INK);
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.setCompoundDrawablesWithIntrinsicBounds(getApplicationInfo().icon,0,0,0);
        LinearLayout heading=new LinearLayout(this);heading.setGravity(Gravity.CENTER_VERTICAL);
        title.setTextSize(22);
        heading.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        heading.addView(button("文件管理",false,v->library(null)),new LinearLayout.LayoutParams(dp(98),dp(44)));
        put(root,heading,4);
        put(root,text("v1.5.0   ·   直链 / X 媒体 / BT / M3U8 / DASH",14,GREY),14);
        input=new EditText(this);input.setId(101);input.setHint("每行一个链接，整帖下载全部媒体");input.setTextColor(INK);
        input.setTextSize(16);input.setMinLines(3);input.setMaxLines(7);input.setGravity(Gravity.TOP);
        input.setPadding(dp(14),dp(14),dp(14),dp(14));input.setBackground(bg(0xffffffff));put(root,input,10);
        if(Intent.ACTION_SEND.equals(getIntent().getAction()))input.setText(getIntent().getStringExtra(Intent.EXTRA_TEXT));
        LinearLayout options=new LinearLayout(this);
        threads=new Spinner(this);
        threads.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,
            new String[]{"智能 ≤128 路","单连接","最多 4 路","最多 8 路","最多 16 路","最多 32 路","最多 64 路"}));
        threads.setSelection(0);
        options.addView(threads,new LinearLayout.LayoutParams(0,dp(52),1));
        options.addView(button("选择 BT 种子",false,v->{
            Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE);
            try{startActivityForResult(pick,10);}catch(ActivityNotFoundException e){message.setText("未找到文件选择器");}
        }),new LinearLayout.LayoutParams(0,dp(52),1));
        put(root,options,12);
        gif=new CheckBox(this);
        gif.setText("动图另存 GIF，同时保留原始 MP4");
        gif.setTextColor(INK);
        gif.setChecked(getSharedPreferences("jobs",0).getBoolean("gif",true));
        gif.setOnCheckedChangeListener((v,on)->getSharedPreferences("jobs",0).edit().putBoolean("gif",on).apply());
        put(root,gif,6);
        add=button("开始下载",true,v->submit());put(root,add,12);
        message=text(prefs.summary(),14,GREY);put(root,message,10);
        notifyButton=button("通知",false,v->notifications());
        put(root,buttons(button("下载设置",false,v->prefs.edit(null,null)),button("保存目录",false,v->folder(null)),notifyButton),10);
        put(root,buttons(button("播放本地文件",false,v->{
            Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE);
            try{startActivityForResult(pick,11);}catch(ActivityNotFoundException e){message.setText("未找到文件选择器");}
        }),button("系统下载列表",false,v->open(new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)))),9);
        put(root,text("最近任务",20,INK),20);
        list=column();put(root,list,4);setContentView(scroll);
    }
    protected void onResume(){
        super.onResume();notificationLabel();refresh();timer.postDelayed(tick,1250);
    }
    protected void onPause(){timer.removeCallbacks(tick);super.onPause();}
    protected void onSaveInstanceState(Bundle out){prefs.save(out);super.onSaveInstanceState(out);}
    private void library(String uri){
        open(new Intent(this,LibraryActivity.class).putExtra("focus",uri));
    }
    private void notificationLabel(){
        notifyButton.setText(getSystemService(NotificationManager.class).areNotificationsEnabled()?"通知设置":"开启通知");
    }
    private void notifications(){
        String permission=android.Manifest.permission.POST_NOTIFICATIONS;
        if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(permission)!=PackageManager.PERMISSION_GRANTED&&
                (!getPreferences(0).getBoolean("requested",false)||shouldShowRequestPermissionRationale(permission))){
            getPreferences(0).edit().putBoolean("requested",true).apply();
            requestPermissions(new String[]{permission},15);
        }else open(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,getPackageName()));
    }
    public void onRequestPermissionsResult(int request,String[] permissions,int[] results){
        super.onRequestPermissionsResult(request,permissions,results);notificationLabel();
    }
    private void folder(SavedTask task){
        String current=task==null?prefs.tree():task.tree;
        new AlertDialog.Builder(this).setTitle("保存目录").setMessage("当前目录\n"+TaskPreferences.location(current)+
            (task==null?"\n\n只影响新任务。":"\n\n已下载的分块会保留。"))
            .setNegativeButton("取消",null)
            .setNeutralButton("恢复默认",(d,n)->{prefs.pendingFolder=task==null?null:task.id;prefs.setFolder("");})
            .setPositiveButton("选择目录",(d,n)->{
                prefs.pendingFolder=task==null?null:task.id;
                Intent picker=new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    |Intent.FLAG_GRANT_WRITE_URI_PERMISSION|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    |Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                if(!current.isEmpty())picker.putExtra(DocumentsContract.EXTRA_INITIAL_URI,Uri.parse(current));
                try{startActivityForResult(picker,12);}
                catch(ActivityNotFoundException e){message.setText("系统不支持目录选择");}
            }).show();
    }
    private void open(Intent intent){
        try{startActivity(intent);}catch(RuntimeException e){Toast.makeText(this,"没有可用的打开方式",Toast.LENGTH_SHORT).show();}
    }
    private void showApkFolder(String tree){
        // This downloader does not request install permissions. Hand off to the file manager.
        try{
            startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(ApkFiles.folder(tree),DocumentsContract.Document.MIME_TYPE_DIR));
        }catch(RuntimeException e){
            open(new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS));
        }
    }
    protected void onActivityResult(int request,int result,Intent intent){
        super.onActivityResult(request,result,intent);
        if(result!=RESULT_OK||intent==null||intent.getData()==null||!"content".equals(intent.getData().getScheme()))return;
        if(request==10)confirm(Collections.singleton(intent.getData().toString()),false,true);
        if(request==11)play(intent.getData(),"本地媒体");
        if(request==12){
            int grants=intent.getFlags()&(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            try{
                if(grants!=(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
                    throw new SecurityException();
                getContentResolver().takePersistableUriPermission(intent.getData(),grants);
                prefs.setFolder(intent.getData().toString());
            }catch(SecurityException e){message.setText("未获得此目录的持续读写权限，请重新选择");}
        }
    }
    private void play(Uri uri,String name){
        open(new Intent(this,PlayerActivity.class).setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .putExtra("name",name));
    }
    private void stream(String id,BtStream.Entry file){
        open(new Intent(this,PlayerActivity.class).putExtra("task",id)
            .putExtra("index",file.index).putExtra("name",new File(file.name).getName()));
    }
    private void chooseMedia(String id,List<BtStream.Entry> files){
        if(files.size()==1){stream(id,files.get(0));return;}
        String[] labels=new String[files.size()];
        for(int i=0;i<files.size();i++)labels[i]=files.get(i).name+"  ·  "+size(files.get(i).size)+
            "\n"+BtStream.describe(id,files.get(i).index);
        new AlertDialog.Builder(this).setTitle("选择要播放的文件").setItems(labels,(d,i)->stream(id,files.get(i)))
            .setNegativeButton("取消",null).show();
    }
    private void submit(){
        LinkedHashSet<String> links=new LinkedHashSet<>();
        boolean x=false,bt=false;
        for(String line:input.getText().toString().split("\\n")){
            String s=line.trim();if(s.isEmpty())continue;
            if(s.length()>16000){message.setText("链接过长");return;}
            if(s.startsWith("magnet:?")&&s.contains("xt=urn:bt")){bt=true;links.add(s);continue;}
            Uri u=Uri.parse(s);
            if(!("https".equals(u.getScheme())||"http".equals(u.getScheme()))||u.getHost()==null||u.getUserInfo()!=null||s.contains(" ")){
                message.setText("请检查直链或磁力链接格式");return;
            }
            if(POST.matcher(s).matches())x=true;
            else if(u.getPath().toLowerCase(Locale.ROOT).endsWith(".torrent"))bt=true;
            else if(u.getHost().matches("(?i)(.*\\.)?(x|twitter)\\.com")){
                message.setText("请检查公开 X 帖子地址和媒体序号");return;
            }
            links.add(s);
        }
        if(links.isEmpty()||links.size()>30){message.setText("每次可添加 1 至 30 个链接");return;}
        confirm(links,x,bt);
    }
    private void confirm(Set<String> links,boolean x,boolean bt){
        try{prefs.validate(links);}
        catch(IllegalArgumentException e){message.setText(e.getMessage());return;}
        Set<String> seen=new HashSet<>();
        for(SavedTask task:SavedTask.waiting(this))seen.add(SavedTask.fingerprint(task.source));
        for(DownloadService.Job job:DownloadService.active.values())seen.add(SavedTask.fingerprint(job.task.source));
        JSONArray h=DownloadService.history(this);
        for(int i=0;i<h.length();i++)if(h.optJSONArray(i)!=null)seen.add(h.optJSONArray(i).optString(9));
        int count=0;
        for(String url:links)if(seen.contains(SavedTask.fingerprint(url)))count++;
        if(count>0){
            new AlertDialog.Builder(this).setTitle("发现重复任务")
                .setMessage(count+" 个来源已经在任务列表中。继续会另存一份。")
                .setNegativeButton("取消",null)
                .setPositiveButton("仍然下载",(d,n)->consent(links,x,bt)).show();
        }else consent(links,x,bt);
    }
    private void consent(Set<String> links,boolean x,boolean bt){
        if(!x&&!bt){start(links,false,false);return;}
        String notice=(x?"公开 X 帖子的作者和编号将发送给第三方 api.fxtwitter.com 获取媒体地址。整帖下载全部，带 /photo/N 或 /video/N 只下载第 N 项。\n":"")
            +(bt?"BT 下载期间会向其他节点公开网络地址并上传数据，完成后停止做种。请留意流量和可用空间。\n":"");
        AlertDialog.Builder dialog=new AlertDialog.Builder(this).setTitle("确认下载");
        CheckBox extra=new CheckBox(this);
        extra.setChecked(false);
        CheckBox choose=new CheckBox(this);
        if(bt){
            extra.setText("仅本批次为无 Tracker 的公开磁链补充节点来源");
            extra.setTextSize(15);
            LinearLayout panel=column();
            panel.setPadding(dp(20),dp(12),dp(20),dp(8));
            put(panel,text(notice+"请仅下载有权保存的内容。",15,INK),0);
            choose.setText("多文件种子先选文件，再下载");
            choose.setTextSize(15);
            put(panel,choose,8);
            if(links.stream().anyMatch(Swarm::canAddTrackers)){
                put(panel,extra,6);
                put(panel,text("勾选后，以下公共 Tracker 将收到资源哈希和你的 IP。私有资源请勿勾选。\n"+
                    String.join("、",Swarm.TRACKER_HOSTS),14,GREY),5);
            }
            ScrollView scroll=new ScrollView(this);
            scroll.addView(panel);
            dialog.setView(scroll);
        }else dialog.setMessage(notice+"请仅下载有权保存的内容。");
        dialog.setPositiveButton("同意并下载",(d,w)->start(links,extra.isChecked(),choose.isChecked()))
            .setNegativeButton("取消",null).show();
    }
    private void start(Set<String> links,boolean extraTrackers,boolean choose){
        int n=0;
        for(String url:links){
            Uri u=Uri.parse(url);
            boolean bt=url.startsWith("magnet:")||url.startsWith("content:")||
                    (u.getPath()!=null&&u.getPath().toLowerCase(Locale.ROOT).endsWith(".torrent"));
            Matcher post=POST.matcher(url);
            String name=bt?"BT · "+(url.startsWith("magnet:")?"磁力链接":"种子文件"):
                    post.matches()?"X-"+post.group(2):u.getLastPathSegment();
            if(!bt){
                name=DownloadName.clean(name);
                if(name.isEmpty())name="download";
                if(AdaptiveMedia.supports(url))name=name.replaceFirst("(?i)\\.(mpd|m3u8)$","")+".mp4";
            }
            Intent job=new Intent(this,DownloadService.class).putExtra("url",url).putExtra("name",name)
                .putExtra("extraTrackers",extraTrackers&&Swarm.canAddTrackers(url))
                .putExtra("choose",choose&&bt).putExtra("count",CAPS[threads.getSelectedItemPosition()]).putExtra("bt",bt).putExtra("gif",gif.isChecked());
            prefs.apply(job);
            if(url.startsWith("content:")){
                // Release the picker permission once the private .torrent copy has been made.
                try{getContentResolver().takePersistableUriPermission(u,Intent.FLAG_GRANT_READ_URI_PERMISSION);}
                catch(SecurityException temporaryGrant){/* providers may grant access only for this session */}
                job.setData(u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
            try{startForegroundService(job);n++;}catch(RuntimeException e){message.setText("系统阻止后台下载，请重新打开应用");return;}
        }
        if(n==0)return;
        running=true;
        prefs.submitted();
        message.setText("已提交 "+n+" 个任务 · "+prefs.summary());
        if(!links.iterator().next().startsWith("content:"))input.setText("");
    }
    private String size(long bytes){return android.text.format.Formatter.formatFileSize(this,Math.max(0,bytes));}
    private LinearLayout card(String title,String label){
        LinearLayout row=column();row.setPadding(dp(14),dp(14),dp(14),dp(14));row.setBackground(bg(0xffffffff));
        put(row,text(title,16,INK),0);put(row,text(label,13,GREY),6);put(list,row,10);
        return row;
    }
    private void resumeTask(SavedTask task){
        if(DownloadService.active.containsKey(task.id)||SavedTask.load(this,task.id)==null)return;
        try{running=true;startForegroundService(new Intent(this,DownloadService.class).putExtra("resume",task.id));}
        catch(RuntimeException e){message.setText("无法启动下载服务，请重新打开应用");}
    }
    private void chooseFiles(SavedTask task){
        message.setText("正在读取文件列表…");
        new Thread(()->{
            try{
                List<Swarm.Choice> files=Swarm.choices(task.metadata(this));
                runOnUiThread(()->{
                    if(isFinishing()||isDestroyed())return;
                    message.setText(prefs.summary());
                    String[] entries=new String[files.size()];
                    boolean[] checked=new boolean[files.size()];
                    for(int k=0;k<files.size();k++){
                        Swarm.Choice f=files.get(k);
                        entries[k]=f.path+"  ·  "+size(f.size);
                        checked[k]=task.selected==null||task.selected.get(f.index);
                    }
                    AlertDialog dialog=new AlertDialog.Builder(this).setTitle("选择 BT 文件")
                        .setMultiChoiceItems(entries,checked,(d,n,check)->{
                            checked[n]=check;
                            updateSelection((AlertDialog)d,checked.length);
                        })
                        .setNegativeButton("返回",null).setNeutralButton("全不选",null)
                        .setPositiveButton("下载所选",null).show();
                    // The stock adapter only binds visible rows. Include off-screen files too.
                    for(int k=0;k<checked.length;k++)dialog.getListView().setItemChecked(k,checked[k]);
                    updateSelection(dialog,checked.length);
                    Button toggle=dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
                    toggle.setOnClickListener(v->{
                        boolean all=true;
                        for(boolean b:checked)all&=b;
                        Arrays.fill(checked,!all);
                        for(int k=0;k<checked.length;k++)dialog.getListView().setItemChecked(k,!all);
                        updateSelection(dialog,checked.length);
                    });
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
                        BitSet selection=new BitSet();
                        for(int k=0;k<checked.length;k++)if(dialog.getListView().isItemChecked(k))selection.set(files.get(k).index);
                        if(selection.isEmpty()){
                            Toast.makeText(this,"请至少选择一个文件",Toast.LENGTH_SHORT).show();
                            return;
                        }
                        dialog.dismiss();
                        if(DownloadService.active.containsKey(task.id)||SavedTask.load(this,task.id)==null)return;
                        task.selected=selection;task.state="已暂停";task.save(this);
                        resumeTask(task);
                    });
                });
            }catch(Exception|LinkageError e){
                runOnUiThread(()->message.setText("文件列表不可用，请重新添加种子"));
            }
        },"torrent-files").start();
    }
    private void choosePriority(DownloadService.Job job,List<BtStream.Entry> files){
        String[] entries=new String[files.size()+1];
        entries[0]="自动调度";
        int selected=0;
        for(int i=0;i<files.size();i++){
            BtStream.Entry f=files.get(i);
            entries[i+1]=f.name+"\n"+BtStream.describe(job.task.id,f.index);
            if(job.task.priority==f.index)selected=i+1;
        }
        new AlertDialog.Builder(this).setTitle("优先下载哪一集？")
            .setSingleChoiceItems(entries,selected,(d,k)->{
                d.dismiss();
                if(DownloadService.active.get(job.task.id)!=job||job.sealed)return;
                int index=k==0?-1:files.get(k-1).index;
                job.setPolicy(job.task.limitBps,job.task.budget,job.task.wifiOnly,index);
                BtStream.priority(job.task.id,index);
                refresh();
            }).setNegativeButton("取消",null).show();
    }
    private void controls(LinearLayout row,String action,View.OnClickListener primary,View.OnClickListener remove){
        LinearLayout group=new LinearLayout(this);
        group.addView(button(action,false,primary),new LinearLayout.LayoutParams(0,dp(48),1));
        LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(0,dp(48),1);
        params.leftMargin=dp(8);
        group.addView(button("取消并删除",false,v->new AlertDialog.Builder(this)
            .setMessage("删除任务和未完成的临时文件？已保存的文件会保留。")
            .setPositiveButton("删除",(d,w)->{remove.onClick(v);refresh();})
            .setNegativeButton("返回",null).show()),params);
        put(row,group,10);
    }
    private String eta(long seconds){
        if(seconds<60)return seconds+" 秒";
        if(seconds<3600)return seconds/60+" 分 "+seconds%60+" 秒";
        return seconds/3600+" 小时 "+seconds/60%60+" 分";
    }
    private void updateSelection(AlertDialog dialog,int total){
        int n=dialog.getListView().getCheckedItemCount();
        Button save=dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        save.setText("下载所选 ("+n+")");
        save.setEnabled(n>0);
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setText(n==total?"全不选":"全选");
    }
    private View trend(long[] rates){
        View view=new View(this){
            final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
            protected void onDraw(Canvas canvas){
                long high=1;
                for(long sample:rates)high=Math.max(high,sample);
                p.setColor(BLUE);p.setStrokeWidth(dp(2));p.setStrokeCap(Paint.Cap.ROUND);
                float dx=(float)(getWidth()-dp(4))/(rates.length-1);
                float dy=(float)(getHeight()-dp(4))/high;
                float bottom=getHeight()-dp(2);
                for(int k=1;k<rates.length;k++)
                    canvas.drawLine(dp(2)+(k-1)*dx,bottom-rates[k-1]*dy,dp(2)+k*dx,bottom-rates[k]*dy,p);
            }
        };
        view.setMinimumHeight(dp(30));view.setContentDescription("近期下载速度趋势");return view;
    }
    private void checkApk(Uri uri){
        if(checkingApk!=null)return;
        checkingApk=uri;
        refresh();
        new Thread(()->{
            try{
                ApkFiles.Review review=new ApkFiles.Review(this,uri);
                runOnUiThread(()->{
                    checkingApk=null;
                    if(isFinishing()||isDestroyed())return;
                    refresh();
                    if(review.pkg==null){
                        Toast.makeText(this,"未识别为 APK，原文件未改动",Toast.LENGTH_LONG).show();
                        return;
                    }
                    review.confirm(this,()->renameApk(review));
                });
            }catch(IOException|RuntimeException e){
                runOnUiThread(()->apkResult("检查失败，请检查文件是否存在及可用空间"));
            }
        },"check-apk").start();
    }
    private void renameApk(ApkFiles.Review review){
        checkingApk=review.uri;
        new Thread(()->{
            try{
                String actual=review.rename(getContentResolver());
                runOnUiThread(()->{
                    DownloadService.renamed(this,review.uri,actual);
                    apkResult("已改名为 "+actual);
                });
            }catch(IOException|RuntimeException e){
                runOnUiThread(()->apkResult("未能改名，请在系统下载列表检查文件"));
            }
        },"rename-apk").start();
    }
    private void apkResult(String text){
        checkingApk=null;
        if(isFinishing()||isDestroyed())return;
        refresh();
        Toast.makeText(this,text,Toast.LENGTH_LONG).show();
    }
    private void refresh(){
        list.removeAllViews();
        running=!DownloadService.active.isEmpty();
        for(DownloadService.Job job:DownloadService.active.values()){
            Transfer t=job.tx;
            long rate=job.rate(),done=t.done.get(),total=t.total;
            String stats=size(done)+(total>0?" / "+size(total):"");
            if(total>done&&rate>0)stats+=" · 约剩 "+eta((total-done-1)/rate+1);
            String phase=job.pause?"正在暂停":job.discard?"正在删除":t.phase;
            if(!job.task.bt&&t.activeParts>0)phase+=" · 并行 "+t.activeParts+" 路";
            if(t.retries>0)phase+=" · 重试 "+t.retries;
            if(job.task.wifiOnly)stats+=" · 仅 Wi-Fi";
            if(job.task.limitBps>0)stats+=" · 限速 "+job.task.limitBps/1024+" KiB/s";
            if(job.task.budget>0)stats+="\n已用流量 "+size(t.used.get())+" / "+size(job.task.budget);
            LinearLayout row=card(job.task.customName.isEmpty()?job.name:job.task.customName,phase+" · "+size(rate)+"/s\n"+stats);
            ProgressBar bar=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
            bar.setIndeterminate(total<=0);
            if(total>0)bar.setProgress((int)(100.0*done/total));
            put(row,bar,8);
            if(done>0)put(row,trend(job.rates),8);
            if(job.task.bt&&!t.cancelled&&!job.sealed){
                List<BtStream.Entry> playable=BtStream.list(job.task.id);
                if(!playable.isEmpty()){
                    Button play=button("边下边播",true,v->chooseMedia(job.task.id,playable));
                    if(playable.size()>1)put(row,buttons(play,button("优先选集",false,v->choosePriority(job,playable))),10);
                    else put(row,play,10);
                    for(BtStream.Entry f:playable)if(f.index==job.task.priority){
                        put(row,text("优先 · "+f.name+" · "+BtStream.describe(job.task.id,f.index),13,BLUE),6);
                        break;
                    }
                }
            }
            if(!t.cancelled&&!job.sealed){
                put(row,button("任务设置",false,v->prefs.edit(job.task,job)),8);
                controls(row,"暂停",v->{job.stop(false);refresh();},v->job.stop(true));
            }
        }
        for(SavedTask task:SavedTask.waiting(this)){
            String stats=task.total>0?" · "+size(task.done)+" / "+size(task.total):"";
            LinearLayout row=card(task.customName.isEmpty()?task.name:task.customName,task.state+stats);
            put(row,buttons(button("任务设置",false,v->prefs.edit(task,null)),button("更换目录",false,v->folder(task))),9);
            String label=task.needsSelection()?"选择文件":task.state.contains("失败")?"重试":"继续";
            controls(row,label,v->{
                if(task.needsSelection())chooseFiles(task);
                else {v.setEnabled(false);resumeTask(task);}
            },v->DownloadService.discard(this,task));
        }
        JSONArray history=DownloadService.history(this);
        for(int i=0;i<Math.min(history.length(),visibleHistory);i++){
            JSONArray item=history.optJSONArray(i);
            if(item==null)continue;
            String uri=item.optString(2);
            boolean playable=PlayerActivity.supports(item.optString(0))&&uri.startsWith("content:");
            boolean apk="apk".equals(DownloadName.extension(item.optString(0)))&&uri.startsWith("content:");
            JSONArray tracks=item.optJSONArray(4);
            JSONArray files=item.optJSONArray(5);
            boolean multiple=files!=null&&files.length()>1;
            String detail=item.optString(1)+" · "+size(item.optLong(3));
            if(!item.optString(8).isEmpty())detail+=" · SHA-256 一致";
            LinearLayout row=card(item.optString(0),detail+
                (uri.isEmpty()?"":playable?" · 点击播放":tracks!=null?" · 选集播放":apk?" · 查看安装包目录":multiple?" · 查看文件":" · 点击打开"));
            if(multiple)put(row,button("管理 "+files.length()+" 个文件",false,v->library(LibraryIndex.groupId(item))),8);
            if(!uri.isEmpty())row.setOnClickListener(v->{
                if(tracks!=null){
                    String[] names=new String[tracks.length()];
                    for(int k=0;k<names.length;k++)names[k]=tracks.optJSONArray(k).optString(0);
                    new AlertDialog.Builder(this).setTitle("播放已下载文件").setItems(names,(d,k)->
                        open(PlayerActivity.playlist(this,tracks,k)))
                        .setNegativeButton("系统下载列表",(d,k)->open(new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))).show();
                }else if(playable)play(Uri.parse(uri),item.optString(0));
                else if(multiple)library(LibraryIndex.groupId(item));
                else if(uri.equals("downloads"))open(new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS));
                else if(apk)showApkFolder(item.optString(6));
                else open(new Intent(Intent.ACTION_VIEW,Uri.parse(uri)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
            });
            if(uri.startsWith("content://media/")&&!playable&&tracks==null&&DownloadName.mayLackSuffix(item.optString(0))){
                Uri file=Uri.parse(uri);
                Button check=button(file.equals(checkingApk)?"正在检查…":"检查 APK 后缀",false,
                    v->checkApk(file));
                check.setEnabled(checkingApk==null);
                put(row,check,8);
            }
            if(playable)row.setOnLongClickListener(v->{
                open(new Intent(Intent.ACTION_VIEW,Uri.parse(uri)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
                return true;
            });
        }
        if(history.length()>visibleHistory)put(list,button("查看更多记录",false,v->{visibleHistory+=20;refresh();}),10);
        if(list.getChildCount()==0)put(list,text("暂无下载任务",15,GREY),12);
    }
}
