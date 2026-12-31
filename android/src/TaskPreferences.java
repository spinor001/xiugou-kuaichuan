package io.github.spinor001.xiugou;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.text.InputType;
import android.view.View;
import android.widget.*;
import java.util.*;

/** Defaults for future jobs. Output names and expected checksums only apply once. */
final class TaskPreferences {
    private final Activity context;
    private final SharedPreferences defaults;
    private final Runnable changed;
    private String name="",checksum="";
    String pendingFolder;

    TaskPreferences(Activity activity,Bundle saved,Runnable changed){
        context=activity;
        defaults=context.getSharedPreferences("download-options",Context.MODE_PRIVATE);
        this.changed=changed;
        if(saved!=null){
            name=saved.getString("nextName","");
            checksum=saved.getString("nextHash","");
            pendingFolder=saved.getString("pendingFolder");
        }
    }
    void save(Bundle out){
        out.putString("nextName",name);out.putString("nextHash",checksum);
        out.putString("pendingFolder",pendingFolder);
    }
    String tree(){return defaults.getString("tree","");}
    static String location(String tree){
        if(tree==null||tree.isEmpty())return DownloadService.FOLDER;
        try{
            String id=DocumentsContract.getTreeDocumentId(Uri.parse(tree));
            return id.startsWith("primary:")?id.substring(8):id;
        }catch(RuntimeException invalid){return "请重新选择目录";}
    }
    void setFolder(String value){
        if(pendingFolder==null)defaults.edit().putString("tree",value).apply();
        else{
            SavedTask task=SavedTask.load(context,pendingFolder);
            if(task==null||DownloadService.active.containsKey(pendingFolder)){
                toast("任务状态已变化，请先暂停再选择目录");
            }else{
                task.tree=value;task.save(context);toast("保存到 "+location(value));
            }
        }
        pendingFolder=null;
        changed.run();
    }
    String summary(){
        long rate=defaults.getLong("limitBps",0),budget=defaults.getLong("budget",0);
        return "保存到 "+location(tree())+(rate==0?"":" · "+rate/1024+" KiB/s")+
            (budget==0?"":" · 上限 "+budget/1048576+" MiB")+
            (defaults.getBoolean("wifiOnly",false)?" · 仅 Wi-Fi":"")+
            (name.isEmpty()?"":"\n下次另存为 "+name)+(checksum.isEmpty()?"":" · 校验 SHA-256");
    }
    void validate(Set<String> links){
        if(name.isEmpty()&&checksum.isEmpty())return;
        String url=links.iterator().next();
        if(links.size()!=1||!(SavedTask.validDirect(url)||AdaptiveMedia.supports(url)))
            throw new IllegalArgumentException("自定义文件名和校验值仅适用于单个直链或点播任务，请修改下载设置");
    }
    void apply(Intent intent){
        intent.putExtra("tree",tree()).putExtra("customName",name).putExtra("sha256",checksum)
            .putExtra("limitBps",defaults.getLong("limitBps",0)).putExtra("budget",defaults.getLong("budget",0))
            .putExtra("wifiOnly",defaults.getBoolean("wifiOnly",false));
    }
    void submitted(){name=checksum="";}
    private int dp(int unit){return Math.round(context.getResources().getDisplayMetrics().density*unit);}
    private void toast(String s){Toast.makeText(context,s,Toast.LENGTH_LONG).show();}
    private TextView label(LinearLayout box,String value){
        TextView t=new TextView(context);t.setText(value);t.setTextColor(0xff405578);t.setTextSize(14);
        t.setPadding(0,dp(9),0,dp(2));box.addView(t);
        return t;
    }
    private EditText field(LinearLayout box,String title,String value,String hint,boolean numeric){
        TextView t=label(box,title);
        EditText input=new EditText(context);
        input.setId(View.generateViewId());t.setLabelFor(input.getId());
        input.setTextSize(16);input.setSingleLine(true);
        input.setInputType(numeric?InputType.TYPE_CLASS_NUMBER:
            InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setHint(hint);input.setText(value);input.setSelectAllOnFocus(true);
        box.addView(input,new LinearLayout.LayoutParams(-1,-2));
        return input;
    }
    private static long amount(EditText input,long unit,long maximum){
        String value=input.getText().toString().trim();
        if(value.isEmpty())return 0;
        try{
            long n=Long.parseLong(value);
            if(n>=0&&n<=maximum)return n*unit;
        }catch(NumberFormatException ignored){}
        throw new IllegalArgumentException("请输入 0 至 "+maximum+" 的整数");
    }
    private static String units(long amount,long unit){return amount>0?Long.toString(amount/unit):"";}

    void edit(SavedTask task,DownloadService.Job active){
        boolean create=task==null,live=active!=null;
        ScrollView scroll=new ScrollView(context);
        LinearLayout box=new LinearLayout(context);box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22),dp(6),dp(22),dp(8));scroll.addView(box);
        if(!create)label(box,task.name+"\n保存到 "+location(task.tree));
        boolean direct=create||task.canReplace()||AdaptiveMedia.supports(task.source);
        EditText custom=!live&&direct?field(box,create?"下一个单文件任务的文件名":"另存为",
            create?name:task.customName,"留空自动识别后缀",false):null;
        EditText url=!create&&!live&&task.canReplace()?field(box,"替换失效直链","","留空不变，继续时重新核对分块",false):null;
        if(url!=null)url.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI);
        EditText rate=field(box,"每任务限速（KiB/s）",units(create?defaults.getLong("limitBps",0):task.limitBps,1024),
            "0 表示不限速",true);
        EditText budget=field(box,"每任务累计流量上限（MiB）",units(create?defaults.getLong("budget",0):task.budget,1048576),
            "达到后暂停，0 表示不限",true);
        if(!create)label(box,"已用 "+android.text.format.Formatter.formatFileSize(context,live?active.tx.used.get():task.used));
        CheckBox wifi=new CheckBox(context);wifi.setText("仅在 Wi-Fi 下下载");wifi.setTextSize(16);
        wifi.setChecked(create?defaults.getBoolean("wifiOnly",false):task.wifiOnly);box.addView(wifi);
        EditText hash=!live&&direct?field(box,"预期 SHA-256（选填）",create?checksum:task.sha256,
            "64 位十六进制，保存前核对",false):null;
        label(box,(create?"文件名与校验值仅用于下一条直链或点播，其他设置会保留。\n":"")+
            "流量按下载数据估算，含重试，不计上传和协议开销。BT 采样可能略超上限。");
        TextView warning=label(box,"");warning.setTextColor(0xffb62d2d);
        AlertDialog dialog=new AlertDialog.Builder(context).setTitle(create?"下载设置":"任务设置")
            .setView(scroll).setPositiveButton("保存",null).setNegativeButton("取消",null)
            .setNeutralButton("重置",null).show();
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v->{
            for(EditText f:new EditText[]{rate,budget,url,custom,hash})if(f!=null)f.setText("");
            wifi.setChecked(false);warning.setText("");
        });
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            try{
                long bps=amount(rate,1024,1048576),cap=amount(budget,1048576,1073741824);
                String filename=custom==null?"":custom.getText().toString().trim();
                if(!DownloadName.clean(filename).equals(filename))throw new IllegalArgumentException("请检查文件名，不能含路径或超过 200 个字节");
                String digest=hash==null?"":hash.getText().toString().trim().toLowerCase(Locale.ROOT);
                if(!digest.isEmpty()&&!digest.matches("[0-9a-f]{64}"))throw new IllegalArgumentException("请输入完整的 64 位 SHA-256");
                if(create){
                    name=filename;checksum=digest;
                    defaults.edit().putLong("limitBps",bps).putLong("budget",cap)
                        .putBoolean("wifiOnly",wifi.isChecked()).apply();
                }else{
                    DownloadService.Job current=DownloadService.active.get(task.id);
                    if(current!=active||live&&current.sealed||!live&&SavedTask.load(context,task.id)==null)
                        throw new IllegalArgumentException("任务状态已变化，请重新打开设置");
                    if(live)current.setPolicy(bps,cap,wifi.isChecked(),task.priority);
                    else{
                        if(url!=null&&!url.getText().toString().trim().isEmpty())
                            task.replaceSource(url.getText().toString().trim());
                        task.limitBps=bps;task.budget=cap;task.wifiOnly=wifi.isChecked();
                        task.customName=filename;task.sha256=digest;task.save(context);
                    }
                }
                dialog.dismiss();changed.run();
                if(!create)toast(live?"设置已更新":"设置已保存，点继续或重试生效");
            }catch(IllegalArgumentException error){
                warning.setText(error.getMessage());scroll.post(()->scroll.fullScroll(View.FOCUS_DOWN));
            }
        });
    }
}
