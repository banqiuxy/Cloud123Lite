"""Run the compiled Gradle JUnit suite without Gradle's non-ASCII worker-launcher issue."""
from pathlib import Path
import subprocess
import zipfile
import os
import re
import sys
if hasattr(sys.stdout, 'reconfigure'):
 sys.stdout.reconfigure(encoding='utf-8', errors='replace')
ROOT = Path(__file__).resolve().parents[1]
paths = (ROOT / 'app/build/unit-test-classpath.txt').read_text(encoding='utf-8').splitlines()
urls = []
for value in paths:
 path = Path(value)
 if not path.exists():
  if path.suffix == '.jar': raise SystemExit(f'Missing compiled test dependency: {path}')
  continue  # Gradle includes optional empty generated-resource directories.
 urls.append(path.as_uri() + ('/' if path.is_dir() else ''))
# Manifest URLs avoid platform code-page parsing of Unicode argument files.
text = 'Class-Path: ' + ' '.join(urls)
lines = []
while text:
 lines.append(text[:70]); text = (' ' + text[70:]) if text[70:] else ''
manifest = 'Manifest-Version: 1.0\r\n' + '\r\n'.join(lines) + '\r\n\r\n'
jar = ROOT / 'app/build/junit-classpath.jar'
with zipfile.ZipFile(jar, 'w') as out:
 out.writestr('META-INF/MANIFEST.MF', manifest.encode('ascii'))
java = str(Path(os.environ['JAVA_HOME'])/'bin/java.exe') if os.environ.get('JAVA_HOME') else 'java'
# 自动收集测试类，避免新增上传/下载回归用例后，直接运行器仍只执行原来的两个类。
tests = []
for source in sorted((ROOT / 'app/src/test').rglob('*Test.kt')):
 text = source.read_text(encoding='utf-8-sig')
 package = re.search(r'^package\s+([\w.]+)', text, re.MULTILINE)
 classes = re.findall(r'^class\s+(\w+Test)\b', text, re.MULTILINE)
 if package:
  tests.extend(f'{package.group(1)}.{name}' for name in classes)
if not tests:
 raise SystemExit('No JUnit test classes found')
result = subprocess.run([java, '-Dfile.encoding=UTF-8', '-cp', str(jar), 'org.junit.runner.JUnitCore', *tests],
 cwd=ROOT, text=True, encoding='utf-8', errors='replace', stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
(ROOT / 'app/build/junit-direct-results.txt').write_text(result.stdout, encoding='utf-8')
print(result.stdout)
raise SystemExit(result.returncode)
