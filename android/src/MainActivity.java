package io.github.spinor001.xiugou;

import android.app.*;
import android.content.*;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.*;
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
    private final Runnable tick=new Runnable(){public void run(){refresh();timer.postDelayed(this,1500);}};
    private LinearLayout list;
    private EditText input;
    private Button add;
    private Spinner threads;
    private TextView message;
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
        Button b=new Button(this);b.setText(label);b.setTextSize(16);b.setTextColor(main?0xffffffff:BLUE);
        b.setBackground(bg(main?BLUE:0xffe7eeff));b.setOnClickListener(action);return b;
    }
    public void onCreate(Bundle state){
        super.onCreate(state);
        getWindow().setStatusBarColor(BLUE);
        ScrollView scroll=new ScrollView(this);scroll.setBackgroundColor(0xfff4f6fb);
        LinearLayout root=column();root.setPadding(dp(20),dp(20),dp(20),dp(36));scroll.addView(root);
        TextView title=text("  "+getApplicationInfo().loadLabel(getPackageManager()),24,INK);
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.setCompoundDrawablesWithIntrinsicBounds(getApplicationInfo().icon,0,0,0);
        put(root,title,4);
        put(root,text("X 图片 / 动图 / 视频、直链、磁力、BT",15,GREY),18);
        input=new EditText(this);input.setId(101);input.setHint("每行一个链接，整帖下载全部媒体");input.setTextColor(INK);
        input.setTextSize(16);input.setMinLines(3);input.setMaxLines(7);input.setGravity(Gravity.TOP);
        input.setPadding(dp(14),dp(14),dp(14),dp(14));input.setBackground(bg(0xffffffff));put(root,input,10);
        if(Intent.ACTION_SEND.equals(getIntent().getAction()))input.setText(getIntent().getStringExtra(Intent.EXTRA_TEXT));
        LinearLayout options=new LinearLayout(this);
        threads=new Spinner(this);
        threads.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,
            new String[]{"单连接","4 路加速","8 路加速","16 路加速"}));
        threads.setSelection(2);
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
        message=text("保存到 Download / 修狗快传",14,GREY);put(root,message,10);
        put(root,button("打开系统下载列表",false,v->open(new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))),14);
        put(root,text("最近任务",20,INK),24);
        list=column();put(root,list,4);setContentView(scroll);
    }
    protected void onResume(){super.onResume();tick.run();}
    protected void onPause(){timer.removeCallbacks(tick);super.onPause();}
    private void open(Intent intent){
        try{startActivity(intent);}catch(RuntimeException e){Toast.makeText(this,"没有可用的打开方式",Toast.LENGTH_SHORT).show();}
    }
    protected void onActivityResult(int request,int result,Intent intent){
        super.onActivityResult(request,result,intent);
        if(request==10&&result==RESULT_OK&&intent!=null&&intent.getData()!=null&&"content".equals(intent.getData().getScheme())){
            confirm(Collections.singleton(intent.getData().toString()),false,true);
        }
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
            else if(u.getHost().matches("(?i)(.*\\.)?(x|twitter)\\.com")||u.getPath().matches("(?i).*\\.(mpd|m3u8)")){
                message.setText("请使用公开 X 帖子或文件直链，流媒体 请使用桌面版");return;
            }
            links.add(s);
        }
        if(links.isEmpty()||links.size()>30){message.setText("每次可添加 1 至 30 个链接");return;}
        confirm(links,x,bt);
    }
    private void confirm(Set<String> links,boolean x,boolean bt){
        if(!x&&!bt){start(links,false);return;}
        String notice=(x?"公开 X 帖子的作者和编号将发送给第三方 api.fxtwitter.com 获取媒体地址。整帖下载全部，带 /photo/N 或 /video/N 只下载第 N 项。\n":"")
            +(bt?"BT 下载期间会向其他节点公开网络地址并上传数据，完成后停止做种。请留意流量和可用空间。\n":"");
        AlertDialog.Builder dialog=new AlertDialog.Builder(this).setTitle("确认下载");
        CheckBox extra=new CheckBox(this);
        extra.setChecked(false);
        if(links.stream().anyMatch(Swarm::canAddTrackers)){
            extra.setText("仅本批次为无 Tracker 的公开磁链补充节点来源");
            extra.setTextSize(15);
            LinearLayout panel=column();
            panel.setPadding(dp(20),dp(12),dp(20),dp(8));
            put(panel,text(notice+"请仅下载有权保存的内容。",15,INK),0);
            put(panel,extra,12);
            put(panel,text("勾选后，以下公共 Tracker 将收到资源哈希和你的 IP。私有资源请勿勾选。\n"+
                String.join("、",Swarm.TRACKER_HOSTS),14,GREY),5);
            ScrollView scroll=new ScrollView(this);
            scroll.addView(panel);
            dialog.setView(scroll);
        }else dialog.setMessage(notice+"请仅下载有权保存的内容。");
        dialog.setPositiveButton("同意并下载",(d,w)->start(links,extra.isChecked()))
            .setNegativeButton("取消",null).show();
    }
    private void start(Set<String> links,boolean extraTrackers){
        int n=0;
        for(String url:links){
            Uri u=Uri.parse(url);
            boolean bt=url.startsWith("magnet:")||url.startsWith("content:")||
                    (u.getPath()!=null&&u.getPath().toLowerCase(Locale.ROOT).endsWith(".torrent"));
            Matcher post=POST.matcher(url);
            String name=bt?"BT · "+(url.startsWith("magnet:")?"磁力链接":"种子文件"):
                    post.matches()?"X-"+post.group(2):u.getLastPathSegment();
            if(!bt){
                if(name==null||name.isEmpty())name="download";
                name=name.replaceAll("[^\\p{L}\\p{N}._ -]","_");
                if(name.length()>60)name=name.substring(name.length()-60);
                if(name.startsWith("."))name="download"+name;
            }
            Intent job=new Intent(this,DownloadService.class).putExtra("url",url).putExtra("name",name)
                .putExtra("extraTrackers",extraTrackers&&Swarm.canAddTrackers(url))
                .putExtra("count",new int[]{1,4,8,16}[threads.getSelectedItemPosition()]).putExtra("bt",bt).putExtra("gif",gif.isChecked());
            if(url.startsWith("content:"))job.setData(u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try{startForegroundService(job);n++;}catch(RuntimeException e){message.setText("系统阻止后台下载，请重新打开应用");return;}
        }
        message.setText("已提交 "+n+" 个任务 · 保存到 Download/修狗快传");
        if(!links.iterator().next().startsWith("content:"))input.setText("");
    }
    private String size(long bytes){return android.text.format.Formatter.formatFileSize(this,Math.max(0,bytes));}
    private LinearLayout card(String title,String label){
        LinearLayout row=column();row.setPadding(dp(14),dp(14),dp(14),dp(14));row.setBackground(bg(0xffffffff));
        put(row,text(title,16,INK),0);put(row,text(label,13,GREY),6);put(list,row,10);
        return row;
    }
    private void refresh(){
        list.removeAllViews();
        for(DownloadService.Job job:DownloadService.active.values()){
            Transfer t=job.tx;
            String stats=size(t.done.get())+(t.total>0?" / "+size(t.total):"");
            LinearLayout row=card(job.name,t.phase+" · "+size(job.rate())+"/s\n"+stats);
            ProgressBar bar=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
            bar.setIndeterminate(t.total<=0);
            if(t.total>0)bar.setProgress((int)(100.0*t.done.get()/t.total));
            put(row,bar,8);
            if(!t.cancelled)put(row,button("取消下载",false,v->{
                t.phase="正在取消";t.cancel();v.setEnabled(false);
            }),8);
        }
        JSONArray history=DownloadService.history(this);
        for(int i=0;i<history.length();i++){
            JSONArray item=history.optJSONArray(i);
            String uri=item.optString(2);
            LinearLayout row=card(item.optString(0),item.optString(1)+" · "+size(item.optLong(3))+(uri.isEmpty()?"":" · 点击打开"));
            if(!uri.isEmpty())row.setOnClickListener(v->{
                if(uri.equals("downloads"))open(new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS));
                else open(new Intent(Intent.ACTION_VIEW,Uri.parse(uri)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
            });
        }
        if(list.getChildCount()==0)put(list,text("暂无下载任务",15,GREY),12);
    }
}
