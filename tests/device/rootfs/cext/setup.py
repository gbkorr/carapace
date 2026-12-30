from setuptools import setup, Extension
setup(name="carapacehello", version="0.1", ext_modules=[Extension("carapacehello", ["hello.c"])])
