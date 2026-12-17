"""Rewrites the four lambdas in ONNX Runtime 1.20.0's Java sources as plain Java 8 code,
so the old dx dexer (no desugaring) can build them. Usage: python3 patch_ort.py <sources dir>"""
import sys, os
root = sys.argv[1]

def edit(rel, old, new):
    p = os.path.join(root, rel)
    s = open(p, encoding="utf-8").read()
    if old not in s:
        sys.exit("patch_ort: pattern not found in " + rel)
    open(p, "w", encoding="utf-8").write(s.replace(old, new))

p = os.path.join(root, "ai/onnxruntime/TensorInfo.java")
s = open(p, encoding="utf-8").read()
a = s.index("Arrays.stream(dimensionNames)")
end = '.collect(Collectors.joining(","))'
b = s.index(end, a) + len(end)
s = s[:a] + "joinNames(dimensionNames)" + s[b:]
s = s.rstrip()[:-1] + '''
  private static String joinNames(String[] names) {
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < names.length; i++) {
      if (i > 0) b.append(',');
      b.append(names[i].isEmpty() ? "\\"\\"" : names[i]);
    }
    return b.toString();
  }
}
'''
open(p, "w", encoding="utf-8").write(s)

edit("ai/onnxruntime/providers/StringConfigProviderOptions.java",
     '''    return options.entrySet().stream()
        .map(e -> e.getKey() + "=" + e.getValue())
        .collect(Collectors.joining(";", "", ";"));''',
     '''    StringBuilder b = new StringBuilder();
    for (java.util.Map.Entry<String, String> e : options.entrySet()) {
      b.append(e.getKey()).append('=').append(e.getValue()).append(';');
    }
    return b.toString();''')
for cls in ("OrtCUDAProviderOptions", "OrtTensorRTProviderOptions"):
    edit("ai/onnxruntime/providers/%s.java" % cls,
         "super(loadLibraryAndCreate(PROVIDER, () -> create(getApiHandle())));",
         """super(loadLibraryAndCreate(PROVIDER, new OrtProviderSupplier() {
      @Override public long create() throws OrtException { return %s.create(%s.getApiHandle()); }
    }));""" % (cls, cls))
print("patch_ort: ok")
