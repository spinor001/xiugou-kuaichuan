package io.github.spinor001.xiugou;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

/** Filename parsing and the actual single-stream, redirect and Range paths, on loopback. */
public final class DownloadNameTest {
    private static int checks;
    private static void eq(Object expected,Object actual){
        if(!expected.equals(actual))throw new AssertionError("expected "+expected+" got "+actual);
        checks++;
    }
    private static DownloadName named(String disposition){
        return new DownloadName(disposition,"/token","application/octet-stream");
    }
    private static void names(){
        eq("中文+App.apk",named("attachment; filename=fallback.bin; FILENAME*=UTF-8'zh'%E4%B8%AD%E6%96%87+App.apk").suggested("get"));
        eq("café.apk",named("attachment; filename*=iso-8859-1''caf%E9.apk; filename=old.apk").suggested("get"));
        eq("a;b.apk",named("attachment; filename=\"a;b.apk\"; filename*=UTF-8''%Q0").suggested("get"));
        eq("a_b.apk",named("attachment; filename=\"a\\\"b.apk\"").suggested("get"));
        eq("fallback.apk",named("attachment; filename*=UTF-8''%ff; filename=fallback.apk").suggested("get"));
        eq("plain.apk",named("attachment; filename*=UTF-8''..%2F..%5Cplain.apk").suggested("get"));
        eq("file.txt",named("attachment; filename=\"..\\file.txt\"").suggested("get"));
        eq("download.apk",DownloadName.clean(" .apk... "));
        eq("a__b.apk",DownloadName.clean("a\u202e\nb.apk"));
        eq("",DownloadName.clean(".."));
        eq("download",new DownloadName(null,"/",null).suggested(null));
        eq("My+App 1.apk",new DownloadName(null,"/path/My+App%201.apk",null).suggested("get"));
        eq("actual.apk",new DownloadName("attachment; filename=data.bin","/actual.apk",null).suggested("get"));
        eq("original.apk",named("attachment; filename=data.bin").suggested("original.apk"));
        eq("demo.apk",named(null).apk("demo.apk","org.test"));
        eq("mirror.apk",new DownloadName(null,"/mirror.bin",null).apk("mirror.bin","org.test"));
        eq("org.test.apk",named(null).apk("get","org.test"));
        eq("App.apk",DownloadName.apkName("App.APK.bin","org.test"));
        eq("App.2.0.apk",DownloadName.apkName("App.2.0","org.test"));
        eq(true,DownloadName.mayLackSuffix("App.2.0"));
        eq("download.apk",named("attachment; filename=download.apk").apk("get","org.test"));
        eq("chunk.apk",named("attachment; filename=res.bin").withBlock(
                named("attachment; filename=chunk.apk")).suggested("get"));
        eq(true,new DownloadName(null,"/x","APPLICATION/VND.ANDROID.PACKAGE-ARCHIVE; charset=binary").claimsApk("get"));
        eq(true,named("attachment; filename=App.APK").claimsApk("get"));
        eq(false,named(null).claimsApk("test.apk.sha256"));
        eq(false,DownloadName.ambiguous("bundle.apks"));
        eq(true,DownloadName.ambiguous("download.BIN"));
        eq(true,DownloadName.ambiguous("download"));
        String longName=DownloadName.clean(String.join("",java.util.Collections.nCopies(300,"测试🐶"))+".apk");
        eq(true,longName.endsWith(".apk")&&longName.getBytes(StandardCharsets.UTF_8).length<=200);
        eq(longName,new String(longName.getBytes(StandardCharsets.UTF_8),StandardCharsets.UTF_8));
        String escapes=String.join("",java.util.Collections.nCopies(3000,"\\\\"));
        eq("valid.apk",named("attachment; filename=\""+escapes+"valid.apk\"").suggested("get"));
    }

    private static final byte[] DATA={1,2,3,4,5};
    private static void respond(HttpExchange x)throws IOException{
        try{
            String path=x.getRequestURI().getPath(),range=x.getRequestHeaders().getFirst("Range");
            if(path.equals("/redirect")){
                x.getResponseHeaders().set("Location","/actual.apk?token=ignored");
                x.sendResponseHeaders(302,-1);
                return;
            }
            if(path.equals("/fallback")&&range!=null){x.sendResponseHeaders(416,-1);return;}
            boolean partial=range!=null&&!path.equals("/single");
            boolean probe=partial&&range.equals("bytes=0-0");
            int n=probe?1:DATA.length;
            if(partial)x.getResponseHeaders().set("Content-Range","bytes 0-"+(n-1)+"/"+DATA.length);
            if(path.equals("/single")||path.equals("/fallback")||
                (path.equals("/probe")&&probe)||(path.equals("/block")&&!probe)){
                x.getResponseHeaders().set("Content-Disposition","attachment; filename*=UTF-8''"+path.substring(1)+"%20v1.apk");
            }
            x.sendResponseHeaders(partial?206:200,n);
            x.getResponseBody().write(DATA,0,n);
        }finally{x.close();}
    }
    public static void main(String[] args)throws Exception{
        names();
        File file=File.createTempFile("xg-name-",".tmp");
        HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),8);
        try{
            server.createContext("/",DownloadNameTest::respond);
            server.start();
            String root="http://127.0.0.1:"+server.getAddress().getPort()+"/";
            for(String path:new String[]{"single","fallback","redirect","probe","block"}){
                DownloadName result=new Transfer().download(root+path,file,128);
                eq(path.equals("redirect")?"actual.apk":path+" v1.apk",result.suggested(path));
                eq(true,Arrays.equals(DATA,Files.readAllBytes(file.toPath())));
            }
        }finally{
            server.stop(0);
            Files.deleteIfExists(file.toPath());
        }
        System.out.println("Android download naming: "+checks+" checks passed");
    }
}
