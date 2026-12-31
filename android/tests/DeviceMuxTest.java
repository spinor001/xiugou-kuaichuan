package io.github.spinor001.xiugou;

import java.io.File;

/** Loaded alongside the built APK only on the test emulator. */
public final class DeviceMuxTest {
    public static void main(String[] args)throws Exception{
        if(args.length!=2||!args[0].startsWith("http://10.0.2.2:")||
                !args[1].matches("/data/local/tmp/xg-mux-[A-Za-z0-9]+"))
            throw new IllegalArgumentException("Expected an emulator test directory and local fixture URL");
        File dir=new File(args[1]);
        AdaptiveMedia.download(new Transfer(),args[0],dir,new File(dir,"result.mp4"),4);
    }
}
