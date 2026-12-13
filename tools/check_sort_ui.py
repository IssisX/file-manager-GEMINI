"""Exercise the actual sort tap and visible order on installed APKs, without test hooks."""
import pathlib
import subprocess
import sys
import time
import re
import xml.etree.ElementTree as ET
import tempfile
import uuid

OUT = pathlib.Path("sort-evidence")
OUT.mkdir(exist_ok=True)
NAMES = ["sortcheck-small.bin", "sortcheck-middle.bin", "sortcheck-large.bin"]
SIZES = [1024, 16384, 65536]

def adb(*args, binary=False):
    return subprocess.check_output(["adb", *args], timeout=45, text=not binary)

def sh(*args):
    return adb("shell", *args)

def dump():
    sh("uiautomator", "dump", "/data/local/tmp/sort-window.xml")
    return ET.fromstring(adb("exec-out", "cat", "/data/local/tmp/sort-window.xml"))

def coord(node):
    x1,y1,x2,y2=map(int,re.findall(r"\d+",node.attrib["bounds"]))
    return ((x1+x2)//2,(y1+y2)//2)

def wait(predicate, description, seconds=50):
    end=time.monotonic()+seconds
    while time.monotonic()<end:
        try:
            tree=dump()
            found=predicate(tree)
            if found is not None and found is not False:
                return found
        except (ET.ParseError,subprocess.SubprocessError):
            pass
        time.sleep(.4)
    raise AssertionError("Not observed: "+description)

def find(tree,text):
    return next((n for n in tree.iter("node") if n.get("text")==text),None)

def click(text):
    node=wait(lambda tree:find(tree,text),text)
    sh("input","tap",*map(str,coord(node)))

def order(tree, expected):
    rows=[find(tree,name) for name in expected]
    return all(n is not None for n in rows) and [coord(n)[1] for n in rows]==sorted(coord(n)[1] for n in rows)

def capture(name):
    (OUT/(name+".png")).write_bytes(adb("exec-out","screencap","-p",binary=True))
    try: ET.ElementTree(dump()).write(OUT/(name+".xml"),encoding="utf-8")
    except Exception: pass

def seed():
    # Stage in shell-owned /data/local/tmp, then copy through the shell.
    # Unique fixture avoids FUSE ownership conflicts with preexisting files.
    folder="SortCheck-"+uuid.uuid4().hex[:8]
    target="/sdcard/Download/"+folder
    for attempt in range(12):
        try:
            sh("mkdir","-p",target)
            with tempfile.TemporaryDirectory() as path:
                for name,size in zip(NAMES,SIZES):
                    f=pathlib.Path(path)/name
                    f.write_bytes(bytes(range(256))*(size//256))
                    stage="/data/local/tmp/"+folder+"-"+name
                    adb("push",str(f),stage)
                    sh("cp",stage,target+"/"+name)
                    sh("rm",stage)
                    assert int(sh("stat","-c","%s",target+"/"+name).strip())==size
            return folder
        except subprocess.SubprocessError:
            if attempt==11:raise
            time.sleep(2)

def run(pkg, baseline, mode, width, height, fixture):
    sh("am","force-stop",pkg)
    sh("pm","clear",pkg)
    sh("wm","size",f"{width}x{height}")
    sh("wm","density","480")
    sh("appops","set","--uid",pkg,"MANAGE_EXTERNAL_STORAGE","allow")
    sh("am","start","-W","-n",pkg+"/com.issisx.filemanager.RecoveryActivity")
    if not baseline:
        wait(lambda t:find(t,"Internal storage"),"storage hero")
        capture(mode+"-storage")
    click("Files")
    click("Download")
    click(fixture)
    wait(lambda t:all(find(t,n) is not None for n in NAMES),"folder fixture")
    if not baseline:capture(mode+"-files")
    if baseline:
        click("Name ▾")
        wait(lambda t:order(t,list(reversed(NAMES))),"baseline folder largest first")
        click("Size ▾")
    else:
        click("Name A–Z ▾")
        click("Largest first")
        wait(lambda t:order(t,list(reversed(NAMES))),"folder largest first")
        capture(mode+"-folder-largest")
        click("Largest first ▾")
        click("Smallest first")
        wait(lambda t:order(t,NAMES),"folder smallest first")
        capture(mode+"-folder-smallest")
        print("PASS:",mode,"folder Name/Size interaction",flush=True)
    field=wait(lambda t:next((n for n in t.iter("node") if n.get("class")=="android.widget.EditText"),None),"search field")
    sh("input","tap",*map(str,coord(field)))
    sh("input","text","'sortcheck*'")
    click("Find")
    wait(lambda t:all(find(t,n) is not None for n in NAMES),"three actual fixture files",90)
    click("Sort ▾")
    wait(lambda t:find(t,"Largest first"),"sort choice opens")
    capture(mode+"-sort-open")
    click("Largest first")
    wait(lambda t:order(t,list(reversed(NAMES))),"descending size order")
    capture(mode+"-largest")
    click("Largest first ▾" if baseline else "Sort ▾")
    click("Smallest first")
    wait(lambda t:order(t,NAMES),"ascending size order")
    capture(mode+"-smallest")
    if not baseline:
        click("Grid")
        grid=wait(lambda t:t if all(find(t,n) is not None for n in NAMES) else None,"grid fixture entries")
        positions=[coord(find(grid,n)) for n in NAMES]
        assert len({x for x,y in positions})>=2, "Grid must show multiple columns"
        assert positions==sorted(positions,key=lambda xy:(xy[1],xy[0])), "Grid did not retain sorted order"
        capture(mode+"-grid")
        selection=wait(lambda t:next((n for n in t.iter("node") if n.get("content-desc")=="Select "+NAMES[0]),None),"grid checkbox")
        sh("input","tap",*map(str,coord(selection)))
        wait(lambda t:next((n for n in t.iter("node") if (n.get("text") or "").startswith("1 selected")),None),"selection count")
        click("List")
        wait(lambda t:order(t,NAMES),"list order restored")
        wait(lambda t:next((n for n in t.iter("node") if n.get("content-desc")=="Select "+NAMES[0] and n.get("checked")=="true"),None),"selection retained")
        capture(mode+"-list-restored")
        print("PASS:",mode,"grid columns, list return and shared selection",flush=True)
    # Both interactions must leave the original activity running.
    assert pkg in sh("dumpsys","activity","activities"),"activity absent"
    print("PASS:",mode,"open sort, largest first, smallest first",flush=True)

def main():
    fixture=seed()
    if pathlib.Path("baseline/file-manager.apk").is_file():
        adb("install","-r","baseline/file-manager.apk")
        try:
            run("com.issisx.filemanager.production",True,"baseline-cover",1080,2400,fixture)
            (OUT/"baseline-result.txt").write_text("Reported crash not reproduced on emulator.\n")
        except Exception as e:
            (OUT/"baseline-result.txt").write_text("Baseline interaction failed: "+str(e)+"\n")
            capture("baseline-failure")
            (OUT/"baseline-logcat.txt").write_text(adb("logcat","-d","-t","900"))
    else:
        (OUT/"baseline-result.txt").write_text("Baseline artifact unavailable; candidate test continues.\n")
    adb("install","-r","app/build/outputs/apk/debug/app-debug.apk")
    for mode,w,h in [("candidate-cover",1080,2400),("candidate-inner",2100,2340)]:
        run("com.issisx.filemanager",False,mode,w,h,fixture)
    print("SORT_UI_PASS",flush=True)

if __name__=="__main__":
    try: main()
    except Exception:
        capture("candidate-failure")
        (OUT/"candidate-logcat.txt").write_text(adb("logcat","-d","-t","900"))
        raise
