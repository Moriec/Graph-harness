using System;
using System.IO;
using System.Linq;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Markup;
using Mono.Cecil;
using Mono.Cecil.Cil;
using Mono.Cecil.Rocks;

internal static class PatchSplash
{
    private static void Main(string[] args)
    {
        using (var module = ModuleDefinition.ReadModule(args[0]))
        {
            var window = module.GetType("Squirrel.Update.AnimatedGifWindow");
            var constructor = window.Methods.Single(method => method.IsConstructor && !method.HasParameters);
            constructor.Body.SimplifyMacros();
            var setContent = constructor.Body.Instructions.Single(instruction =>
            {
                var method = instruction.Operand as MethodReference;
                return method != null && method.Name == "set_Content" &&
                    method.DeclaringType.FullName == typeof(ContentControl).FullName;
            });

            var image = new VariableDefinition(module.ImportReference(typeof(UIElement)));
            var panel = new VariableDefinition(module.ImportReference(typeof(Panel)));
            constructor.Body.Variables.Add(image);
            constructor.Body.Variables.Add(panel);

            var parse = module.ImportReference(typeof(XamlReader).GetMethod("Parse", new[] { typeof(string) }));
            var getChildren = module.ImportReference(typeof(Panel).GetProperty("Children").GetGetMethod());
            var insert = module.ImportReference(typeof(UIElementCollection).GetMethod("Insert", new[] { typeof(int), typeof(UIElement) }));

            // Squirrel has already pushed the window and its animated image for the Content assignment.
            // Keep the receiver on the stack and pass a panel containing both the image and the native labels.
            var il = constructor.Body.GetILProcessor();
            foreach (var instruction in new[]
            {
                il.Create(OpCodes.Castclass, image.VariableType),
                il.Create(OpCodes.Stloc, image),
                il.Create(OpCodes.Ldstr, File.ReadAllText(args[1])),
                il.Create(OpCodes.Call, parse),
                il.Create(OpCodes.Castclass, panel.VariableType),
                il.Create(OpCodes.Stloc, panel),
                il.Create(OpCodes.Ldloc, panel),
                il.Create(OpCodes.Callvirt, getChildren),
                il.Create(OpCodes.Ldc_I4_0),
                il.Create(OpCodes.Ldloc, image),
                il.Create(OpCodes.Callvirt, insert),
                il.Create(OpCodes.Ldloc, panel),
            })
            {
                il.InsertBefore(setContent, instruction);
            }

            constructor.Body.OptimizeMacros();
            module.Write(args[2]);
        }
    }
}
