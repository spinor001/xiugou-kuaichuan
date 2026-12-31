package io.github.spinor001.xiugou;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Naming hints from the response that actually supplied the file, not a saved redirect URL. */
final class DownloadName {
    static final String APK_MIME="application/vnd.android.package-archive";
    private static final Pattern PARAM=Pattern.compile(
        ";\\s*([^;=\\s]+)\\s*=\\s*(?:\"((?:[^\"\\\\]++|\\\\.)*+)\"|([^\";]*))");
    private final String header,target;
    private final boolean apkMime;

    DownloadName(String disposition,String path,String mime){
        header=attachment(disposition);
        target=clean(decode(path.substring(path.lastIndexOf('/')+1),"UTF-8"));
        apkMime=mime!=null&&APK_MIME.equalsIgnoreCase(mime.split(";",2)[0].trim());
    }
    static DownloadName from(HttpURLConnection c){
        return new DownloadName(c.getHeaderField("Content-Disposition"),c.getURL().getPath(),
            c.getHeaderField("Content-Type"));
    }
    // Some CDNs omit the attachment name on a one-byte Range probe.
    DownloadName withBlock(DownloadName block){
        if(block==null)return this;
        return new DownloadName(header.isEmpty()||ambiguous(header)&&!ambiguous(block.header)?block.header:header,
            ambiguous(target)&&!ambiguous(block.target)?block.target:target,apkMime||block.apkMime);
    }
    private DownloadName(String header,String target,boolean apkMime){
        this.header=header;this.target=target;this.apkMime=apkMime;
    }
    private static String decode(String value,String charset){
        try{
            // A plus in a path or filename* is literal, not a form-encoded space.
            String text=URLDecoder.decode(value.replace("+","%2B"),charset);
            return text.indexOf('\ufffd')<0?text:"";
        }catch(IOException|IllegalArgumentException e){return "";}
    }
    private static String attachment(String field){
        if(field==null||field.length()>8192)return "";
        String fallback="";
        Matcher params=PARAM.matcher(field);
        while(params.find()){
            String key=params.group(1);
            String value=params.group(2)!=null?
                params.group(2).replace("\\\"","\"").replace("\\\\","\\"):params.group(3).trim();
            if(key.equalsIgnoreCase("filename*")){
                String[] parts=value.split("'",3);
                if(parts.length==3&&(parts[0].equalsIgnoreCase("UTF-8")||parts[0].equalsIgnoreCase("ISO-8859-1"))){
                    String name=clean(decode(parts[2],parts[0]));
                    if(!name.isEmpty())return name;
                }
            }else if(key.equalsIgnoreCase("filename")&&fallback.isEmpty())fallback=clean(value);
        }
        return fallback;
    }
    static String clean(String raw){
        if(raw==null)return "";
        String name=raw.substring(1+Math.max(raw.lastIndexOf('/'),raw.lastIndexOf('\\')))
            .replaceAll("[\\p{Cntrl}\\p{Cf}<>:\"|?*]","_").trim();
        int last=name.length();
        while(last>0&&(name.charAt(last-1)=='.'||name.charAt(last-1)==' '))last--;
        name=name.substring(0,last);
        if(name.startsWith("."))name="download"+name;
        // Leave space for MediaStore's pending prefix and collision suffix.
        int end=name.lastIndexOf('.');
        if(end<0||name.length()-end>20)end=name.length();
        int bytes=name.substring(end).getBytes(StandardCharsets.UTF_8).length;
        int i=0;
        while(i<end){
            int cp=name.codePointAt(i);
            bytes+=cp<128?1:cp<2048?2:cp<65536?3:4;
            if(bytes>200)break;
            i+=Character.charCount(cp);
        }
        return name.substring(0,i)+name.substring(end);
    }
    static String extension(String name){
        int i=name.lastIndexOf('.');
        return i<=0?"":name.substring(i+1).toLowerCase(Locale.ROOT);
    }
    // SAF providers differ in how they handle collisions and case sensitivity.
    static String folded(String name){
        return Normalizer.normalize(name,Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }
    static String available(String name,boolean folder,Set<String> lowerNames){
        int dot=name.lastIndexOf('.');
        if(dot<1||folder)dot=name.length();
        String candidate=name;
        for(int n=1;lowerNames.contains(folded(candidate));n++)
            candidate=name.substring(0,dot)+" ("+n+")"+name.substring(dot);
        return candidate;
    }
    static boolean ambiguous(String name){
        switch(extension(name)){
            case "":case "bin":case "tmp":case "dat":case "download":
            case "php":case "aspx":case "jsp":case "do":return true;
            default:return false;
        }
    }
    static boolean mayLackSuffix(String name){
        // A dotted version at the end of an otherwise extensionless name is still part of the name.
        return ambiguous(name)||extension(name).matches("[0-9]+");
    }
    static String customize(String actual,String custom,boolean movie){
        String chosen=clean(custom);
        if(chosen.isEmpty())return actual;
        String ext=extension(actual);
        if(movie||"apk".equals(ext)){
            String required=movie?"mp4":"apk";
            if(required.equals(extension(chosen)))return chosen;
            if(!extension(chosen).isEmpty()&&!extension(chosen).matches("[0-9]+"))
                chosen=chosen.substring(0,chosen.lastIndexOf('.'));
            return clean(chosen+"."+required);
        }
        if(extension(chosen).isEmpty()&&!ext.isEmpty())return clean(chosen+"."+ext);
        return chosen;
    }
    String suggested(String original){
        String[] names={header,target,clean(original)};
        for(String name:names)if(!ambiguous(name))return name;
        for(String name:names)if(!name.isEmpty())return name;
        return "download";
    }
    boolean claimsApk(String original){
        return apkMime||"apk".equals(extension(header))||"apk".equals(extension(target))
            ||"apk".equals(extension(original));
    }
    String apk(String original,String packageName){
        for(String name:new String[]{header,target,clean(original)})
            if("apk".equals(extension(name)))return apkName(name,packageName);
        return apkName(suggested(original),packageName);
    }
    static String apkName(String name,String packageName){
        String stem=clean(name);
        int dot=stem.lastIndexOf('.');
        if(dot>0&&(ambiguous(stem)||"apk".equals(extension(stem))))stem=stem.substring(0,dot);
        if("apk".equals(extension(stem)))stem=stem.substring(0,stem.length()-4);
        if(stem.isEmpty()||(!"apk".equals(extension(name))&&
                stem.matches("(?i)download|file|get|token|[a-f0-9]{24,}")))stem=packageName;
        return clean(stem+".apk");
    }
}
