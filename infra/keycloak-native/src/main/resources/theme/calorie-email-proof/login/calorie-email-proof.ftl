<#import "template.ftl" as layout>
<@layout.registrationLayout displayMessage=true; section>
  <#if section == "header">${msg("calorieEmailProofTitle")}
  <#elseif section == "form">
    <form action="${url.loginAction}" method="post">
      <label for="email">${msg("email")}</label>
      <input id="email" name="email" type="email" autocomplete="email" maxlength="254" required autofocus>
      <button type="submit">${msg("calorieEmailProofSend")}</button>
    </form>
    <p><a href="${url.loginUrl}">${msg("backToLogin")}</a></p>
  </#if>
</@layout.registrationLayout>
