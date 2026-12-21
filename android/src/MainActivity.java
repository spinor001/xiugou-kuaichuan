package io.github.spinor001.xiugou;

import android.app.*;
import android.content.*;
import android.database.Cursor;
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
    private static final Pattern POST=Pattern.compile("https?://(?:www\\.|mobile\\.)?(?:x|twitter)\\.com/([a-zA-Z0-9_]+)/status/(\\d+)(?:/video/(\\d+))?/?(?:[?#].*)?",Pattern.CASE_INSENSITIVE);
    private final Handler timer=new Handler(Looper.getMainLooper());
    private final Runnable tick=new Runnable(){public void run(){refresh();timer.postDelayed(this,1500);}};
    private DownloadManager dm;
    private LinearLayout list;
    private EditText input;
    private Button add;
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
        dm=(DownloadManager)getSystemService(DOWNLOAD_SERVICE);
        getWindow().setStatusBarColor(BLUE);
        ScrollView scroll=new ScrollView(this);scroll.setBackgroundColor(0xfff4f6fb);
        LinearLayout root=column();root.setPadding(dp(20),dp(20),dp(20),dp(36));scroll.addView(root);
        TextView title=text("  修狗快传",26,INK);
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.setCompoundDrawablesWithIntrinsicBounds(getApplicationInfo().icon,0,0,0);
        put(root,title,4);
        put(root,text("文件直链或公开 X 视频，每行一个链接",15,GREY),18);
        input=new EditText(this);input.setId(101);input.setHint("https://…");input.setTextColor(INK);
        input.setTextSize(16);input.setMinLines(3);input.setMaxLines(7);input.setGravity(Gravity.TOP);
        input.setPadding(dp(14),dp(14),dp(14),dp(14));input.setBackground(bg(0xffffffff));put(root,input,10);
        if(Intent.ACTION_SEND.equals(getIntent().getAction()))input.setText(getIntent().getStringExtra(Intent.EXTRA_TEXT));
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
    private void submit(){
        LinkedHashSet<String> links=new LinkedHashSet<>();
        boolean x=false;
        for(String line:input.getText().toString().split("\\n")){
            String s=line.trim();if(s.isEmpty())continue;
            Uri u=Uri.parse(s);
            if(!("https".equals(u.getScheme())||"http".equals(u.getScheme()))||u.getHost()==null||u.getUserInfo()!=null||s.contains(" ")){
                message.setText("请输入有效的 HTTP 或 HTTPS 链接");return;
            }
            if(POST.matcher(s).matches())x=true;
            else if(u.getHost().matches("(?i)(.*\\.)?(x|twitter)\\.com")||u.getPath().matches("(?i).*\\.(mpd|m3u8|torrent)")){
                message.setText("请使用公开 X 帖子或文件直链，流媒体与 BT 请使用桌面版");return;
            }
            links.add(s);
        }
        if(links.isEmpty()||links.size()>30){message.setText("每次可添加 1 至 30 个链接");return;}
        if(x)new AlertDialog.Builder(this).setTitle("解析公开 X 视频").setMessage("将帖子作者和帖子编号发送至第三方服务 api.fxtwitter.com 获取视频地址。仅下载有权保存的公开内容。")
            .setPositiveButton("同意并下载",(d,w)->start(links)).setNegativeButton("取消",null).show();
        else start(links);
    }
    private String resolve(Matcher m)throws Exception{
        URL endpoint=new URL("https://api.fxtwitter.com/"+m.group(1)+"/status/"+m.group(2));
        HttpURLConnection c=(HttpURLConnection)endpoint.openConnection();
        c.setConnectTimeout(10000);c.setReadTimeout(15000);c.setInstanceFollowRedirects(false);
        try(BufferedReader in=new BufferedReader(new InputStreamReader(c.getInputStream(),"UTF-8"))){
            StringBuilder data=new StringBuilder();String line;
            while((line=in.readLine())!=null){data.append(line);if(data.length()>4000000)throw new IOException();}
            int i=m.group(3)==null?0:Integer.parseInt(m.group(3))-1;
            String url=new JSONObject(data.toString()).getJSONObject("tweet").getJSONObject("media")
                .getJSONArray("videos").getJSONObject(i).getString("url");
            URL video=new URL(url);
            if(!"https".equals(video.getProtocol())||!"video.twimg.com".equals(video.getHost())||!video.getPath().endsWith(".mp4"))throw new IOException();
            return url;
        }finally{c.disconnect();}
    }
    private void start(Set<String> links){
        input.setEnabled(false);add.setEnabled(false);message.setText("正在添加任务…");
        new Thread(()->{
            StringBuilder failed=new StringBuilder();int count=0;
            for(String s:links){
                try{
                    Matcher m=POST.matcher(s);boolean x=m.matches();
                    Uri uri=Uri.parse(x?resolve(m):s);
                    String name=x?"X-"+m.group(2)+".mp4":uri.getLastPathSegment();
                    if(name==null||name.isEmpty())name="download";
                    name=name.replaceAll("[^\\p{L}\\p{N}._ -]","_");
                    if(name.length()>60)name=name.substring(name.length()-60);
                    String path=UUID.randomUUID().toString().substring(0,8)+"-"+name;
                    DownloadManager.Request r=new DownloadManager.Request(uri).setTitle(name)
                        .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS,"修狗快传/"+path)
                        .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                    if(x)r.setMimeType("video/mp4");
                    if(dm.enqueue(r)<0)throw new IOException();
                    count++;
                }catch(Exception e){failed.append(s).append('\n');}
            }
            String result="已提交 "+count+" 个任务"+(failed.length()>0?"，未提交的链接已保留，请检查网络或视频权限":"");
            runOnUiThread(()->{message.setText(result);input.setEnabled(true);input.setText(failed.toString());add.setEnabled(true);});
        }).start();
    }
    private void refresh(){
        try(Cursor c=dm.query(new DownloadManager.Query())){
            list.removeAllViews();
            while(c!=null&&list.getChildCount()<30&&c.moveToNext()){
                long id=c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID));
                int status=c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                long done=c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
                long total=c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
                String title=c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE));
                LinearLayout row=column();row.setPadding(dp(14),dp(14),dp(14),dp(14));row.setBackground(bg(0xffffffff));
                put(row,text(title,16,INK),0);
                String label=status==8?"已完成 · 点击打开":status==16?"失败 · 错误码 "+c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)):status==4?"等待重试":status==2?"下载中":"排队中";
                String stats=android.text.format.Formatter.formatFileSize(this,done);
                if(total>0)stats+=" / "+android.text.format.Formatter.formatFileSize(this,total);
                put(row,text(label+"　"+stats,13,GREY),6);
                ProgressBar bar=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
                bar.setProgress(status==8?100:total>0?(int)(100*done/total):0);put(row,bar,8);
                if(status==8)row.setOnClickListener(v->{
                    Uri file=dm.getUriForDownloadedFile(id);
                    if(file!=null)open(new Intent(Intent.ACTION_VIEW).setDataAndType(file,dm.getMimeTypeForDownloadedFile(id)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
                    else Toast.makeText(this,"文件已移动或删除",Toast.LENGTH_SHORT).show();
                });
                put(list,row,10);
            }
            if(list.getChildCount()==0)put(list,text("暂无下载任务",15,GREY),12);
        }catch(RuntimeException e){message.setText("无法读取任务，请检查系统下载管理器");}
    }
}
